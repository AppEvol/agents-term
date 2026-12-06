mod common;

use serde_json::{json, Value};
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

fn bin_path() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_agentsterm-daemon"))
}

fn free_port() -> u16 {
    TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port()
}

fn make_temp_dir(prefix: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "{prefix}-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn write_exec(path: &Path, body: &str) {
    fs::write(path, body).unwrap();
    fs::set_permissions(path, fs::Permissions::from_mode(0o755)).unwrap();
}

fn seed_split_workspace(
    app_home: &Path,
    active_tab_id: Option<&str>,
    open_tabs: &[Value],
    closed_tabs: &[Value],
    messages_by_tab: &serde_json::Map<String, Value>,
) {
    let tabs_root = app_home.join("agents_tabs");
    fs::create_dir_all(&tabs_root).unwrap();
    fs::write(
        tabs_root.join("workspace.json"),
        json!({ "schemaVersion": 1, "activeTabId": active_tab_id }).to_string(),
    )
    .unwrap();
    let mut lines = String::new();
    for tab in open_tabs {
        let mut t = tab.clone();
        if let Some(obj) = t.as_object_mut() {
            obj.insert("state".into(), json!("open"));
        }
        lines.push_str(&t.to_string());
        lines.push('\n');
    }
    for tab in closed_tabs {
        let mut t = tab.clone();
        if let Some(obj) = t.as_object_mut() {
            obj.insert("state".into(), json!("closed"));
        }
        lines.push_str(&t.to_string());
        lines.push('\n');
    }
    fs::write(tabs_root.join("tabs.jsonl"), lines).unwrap();
    for (tab_id, msgs) in messages_by_tab {
        let tdir = tabs_root.join(tab_id);
        fs::create_dir_all(&tdir).unwrap();
        fs::write(tdir.join("messages.json"), msgs.to_string()).unwrap();
    }
}

struct TestDaemon {
    child: Child,
    port: u16,
    token: String,
}

impl TestDaemon {
    fn start(home: &Path, extra_bin: Option<&Path>) -> Self {
        Self::start_with_app_home(home, None, extra_bin)
    }

    fn start_with_app_home(
        home: &Path,
        app_home_override: Option<&Path>,
        extra_bin: Option<&Path>,
    ) -> Self {
        let trace_args = common::trace_args();
        let trace_args: Vec<&str> = trace_args.iter().filter_map(|a| a.to_str()).collect();
        Self::spawn_with_path(home, app_home_override, extra_bin, false, &trace_args)
    }

    fn start_with_isolated_path(home: &Path, isolated_bin: &Path) -> Self {
        let trace_args = common::trace_args();
        let trace_args: Vec<&str> = trace_args.iter().filter_map(|a| a.to_str()).collect();
        Self::spawn_with_path(home, None, Some(isolated_bin), true, &trace_args)
    }

    /// Starts a daemon with exactly `extra_args` after the usual `serve` arguments.
    fn spawn(
        home: &Path,
        app_home_override: Option<&Path>,
        extra_bin: Option<&Path>,
        extra_args: &[&str],
    ) -> Self {
        Self::spawn_with_path(home, app_home_override, extra_bin, false, extra_args)
    }

    fn spawn_with_path(
        home: &Path,
        app_home_override: Option<&Path>,
        extra_bin: Option<&Path>,
        isolate_path: bool,
        extra_args: &[&str],
    ) -> Self {
        common::stub_gh(home);
        let port = free_port();
        let mut cmd = Command::new(bin_path());
        cmd.args(["serve", "--host", "127.0.0.1", "--port", &port.to_string()])
            .args(extra_args)
            .env("HOME", home)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        if let Some(app_home) = app_home_override {
            cmd.env("AGENTSTERM_HOME", app_home);
        } else {
            cmd.env_remove("AGENTSTERM_HOME");
        }
        if let Some(bin) = extra_bin {
            if isolate_path {
                cmd.env("PATH", bin);
            } else {
                let cur_path = std::env::var("PATH").unwrap_or_default();
                cmd.env("PATH", format!("{}:{cur_path}", bin.display()));
            }
        }
        let mut child = cmd.spawn().expect("spawn daemon");
        let stdout = child.stdout.take().unwrap();
        let mut reader = BufReader::new(stdout);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        assert!(
            line.contains("listening on http://127.0.0.1"),
            "Unexpected startup line: {line}"
        );
        // ISO-8601 UTC timestamp prefix (#61)
        assert!(
            line.contains("T") && line.contains("Z [INFO]"),
            "Missing timestamp: {line}"
        );

        let state_root = app_home_override
            .map(Path::to_path_buf)
            .unwrap_or_else(|| home.join(".agents-term"));
        let cfg: Value =
            serde_json::from_str(&fs::read_to_string(state_root.join("config.json")).unwrap())
                .unwrap();
        let token = cfg["token"].as_str().unwrap().to_string();

        // Drain stdout in background so pipe never blocks.
        thread::spawn(move || {
            let mut sink = String::new();
            let _ = reader.read_to_string(&mut sink);
        });

        Self { child, port, token }
    }

    fn api(&self, method: &str, path: &str, body: Option<Value>) -> (u16, Value) {
        let mut stream = TcpStream::connect(format!("127.0.0.1:{}", self.port)).unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(15)))
            .unwrap();
        let payload = body.map(|b| b.to_string());
        let mut req = format!(
            "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {}\r\nConnection: close\r\n",
            self.port, self.token
        );
        if let Some(ref p) = payload {
            req.push_str("Content-Type: application/json\r\n");
            req.push_str(&format!("Content-Length: {}\r\n", p.len()));
        }
        req.push_str("\r\n");
        stream.write_all(req.as_bytes()).unwrap();
        if let Some(ref p) = payload {
            stream.write_all(p.as_bytes()).unwrap();
        }
        let mut raw = String::new();
        stream.read_to_string(&mut raw).unwrap();
        let (head, body_str) = raw.split_once("\r\n\r\n").unwrap();
        let status: u16 = head
            .lines()
            .next()
            .unwrap()
            .split_whitespace()
            .nth(1)
            .unwrap()
            .parse()
            .unwrap();
        let parsed = serde_json::from_str(body_str).unwrap_or(Value::Null);
        (status, parsed)
    }

    /// Sends a raw request body and returns the raw response body, for image up/downloads.
    fn api_raw(
        &self,
        method: &str,
        path: &str,
        token: Option<&str>,
        body: Option<&[u8]>,
    ) -> (u16, String, Vec<u8>) {
        let mut stream = TcpStream::connect(format!("127.0.0.1:{}", self.port)).unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(15)))
            .unwrap();
        let mut req = format!(
            "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nConnection: close\r\n",
            self.port
        );
        if let Some(token) = token {
            req.push_str(&format!("Authorization: Bearer {token}\r\n"));
        }
        if let Some(bytes) = body {
            req.push_str("Content-Type: application/octet-stream\r\n");
            req.push_str(&format!("Content-Length: {}\r\n", bytes.len()));
        }
        req.push_str("\r\n");
        stream.write_all(req.as_bytes()).unwrap();
        if let Some(bytes) = body {
            // The daemon may answer and close before reading an oversized body to the end.
            let _ = stream.write_all(bytes);
        }
        let mut raw = Vec::new();
        let _ = stream.read_to_end(&mut raw);
        let split = raw
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .expect("HTTP response head");
        let head = String::from_utf8_lossy(&raw[..split]).to_string();
        let status: u16 = head
            .lines()
            .next()
            .unwrap()
            .split_whitespace()
            .nth(1)
            .unwrap()
            .parse()
            .unwrap();
        (status, head.to_ascii_lowercase(), raw[split + 4..].to_vec())
    }

    fn upload_image(&self, tab_id: &str, bytes: &[u8]) -> (u16, Value) {
        let (status, _, body) = self.api_raw(
            "POST",
            &format!("/api/tabs/{tab_id}/attachments"),
            Some(&self.token),
            Some(bytes),
        );
        (status, serde_json::from_slice(&body).unwrap_or(Value::Null))
    }

    fn create_tab(&self, agent: &str, cwd: &Path) -> String {
        let (st, created) = self.api(
            "POST",
            "/api/tabs",
            Some(json!({ "agent": agent, "cwd": cwd.to_string_lossy() })),
        );
        assert_eq!(st, 200, "{created}");
        created["tab"]["id"].as_str().unwrap().to_string()
    }

    fn wait_settled(&self, tab_id: &str, expected_msg_count: usize) -> Value {
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            let (_, resp) = self.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
            let count = resp["messages"].as_array().map(Vec::len).unwrap_or(0);
            let status = resp["tab"]["status"].as_str().unwrap_or("").to_string();
            if count >= expected_msg_count && status != "working" {
                return resp;
            }
            assert!(
                Instant::now() < deadline,
                "Tab did not settle: status={status} msgs={count}"
            );
            thread::sleep(Duration::from_millis(50));
        }
    }

    fn kill_sigkill(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

impl Drop for TestDaemon {
    fn drop(&mut self) {
        unsafe {
            let _ = libc::kill(self.child.id() as libc::pid_t, libc::SIGTERM);
        }
        let deadline = Instant::now() + Duration::from_secs(3);
        while Instant::now() < deadline {
            if let Ok(Some(_)) = self.child.try_wait() {
                return;
            }
            thread::sleep(Duration::from_millis(50));
        }
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

#[test]
fn open_tab_limit_preserves_existing_tabs_and_allows_one_create_in_the_last_slot() {
    let home = make_temp_dir("agentsterm-tab-limit");
    let app_home = home.join(".agents-term");
    let tabs: Vec<_> = (1..=11)
        .map(|id| json!({ "id": format!("old_{id}"), "agent": "claude", "status": "done" }))
        .collect();
    let history = json!([{ "id": "msg_1", "role": "user", "text": "Saved conversation" }]);
    let mut messages_by_tab = serde_json::Map::new();
    messages_by_tab.insert("old_11".to_string(), history.clone());
    seed_split_workspace(&app_home, Some("old_11"), &tabs, &[], &messages_by_tab);

    let daemon = TestDaemon::start(&home, None);
    let create = || daemon.api("POST", "/api/tabs", Some(json!({ "agent": "shell" })));
    for (count, close_id) in [(11, "old_1"), (10, "old_2")] {
        let (_, listing) = daemon.api("GET", "/api/tabs", None);
        assert_eq!(listing["tabs"].as_array().unwrap().len(), count);
        assert_eq!(listing["activeTabId"], "old_11");
        let (status, body) = create();
        assert_eq!(status, 409);
        assert!(body["error"].as_str().unwrap().contains("10 open tabs"));
        assert_eq!(daemon.api("GET", "/api/tabs", None).1, listing);
        assert_eq!(
            daemon
                .api("DELETE", &format!("/api/tabs/{close_id}"), None)
                .0,
            200
        );
    }

    let mut statuses = thread::scope(|scope| {
        let other = scope.spawn(create);
        [create().0, other.join().unwrap().0]
    });
    statuses.sort();
    assert_eq!(statuses, [200, 409]);
    let (_, listing) = daemon.api("GET", "/api/tabs", None);
    assert_eq!(listing["tabs"].as_array().unwrap().len(), 10);
    let (_, transcript) = daemon.api("GET", "/api/tabs/old_11/messages", None);
    let msgs = transcript["messages"].as_array().unwrap();
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0]["id"], "msg_1");
    assert_eq!(msgs[0]["role"], "user");
    assert_eq!(msgs[0]["text"], "Saved conversation");
    drop(daemon);
    fs::remove_dir_all(home).unwrap();
}

/// Regression test for Issue #52: interrupting a Shell command kills its child process group
/// and never allows `finished` to be created after the tab reports interrupted/idle.
#[test]
fn issue_52_interrupt_kills_shell_child_process_group() {
    let home = make_temp_dir("agentsterm-rs-52");
    let work = home.join("scratch");
    fs::create_dir_all(&work).unwrap();
    let daemon = TestDaemon::start(&home, None);

    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "cwd": work.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "sh -c 'touch started && sleep 3 && touch finished'" })),
    );
    assert_eq!(st, 200);

    let started = work.join("started");
    let deadline = Instant::now() + Duration::from_secs(5);
    while !started.exists() && Instant::now() < deadline {
        thread::sleep(Duration::from_millis(50));
    }
    assert!(started.exists(), "started marker never appeared");

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/interrupt"),
        Some(json!({})),
    );
    assert_eq!(st, 200);

    // Wait until tab returns to idle (which must happen only after process exits).
    let idle_deadline = Instant::now() + Duration::from_secs(6);
    loop {
        let (_, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        let tab_status = resp["tab"]["status"].as_str().unwrap_or("");
        let msg_status = resp["messages"]
            .as_array()
            .and_then(|a| a.last())
            .and_then(|m| m["status"].as_str())
            .unwrap_or("");
        if tab_status == "idle" && msg_status == "interrupted" {
            break;
        }
        assert!(
            Instant::now() < idle_deadline,
            "Tab did not settle to idle/interrupted: tab={tab_status} msg={msg_status}"
        );
        thread::sleep(Duration::from_millis(50));
    }

    // Sleep past the original 3-second child delay and confirm `finished` was never created.
    thread::sleep(Duration::from_millis(3200));
    assert!(
        !work.join("finished").exists(),
        "Orphaned child process created 'finished' after interrupt (#52 regression)"
    );
    let _ = fs::remove_dir_all(&home);
}

/// Regression tests for Issues #61 and #62:
/// - #62: `sessionRef` is persisted immediately mid-turn on first discovery so a mid-turn kill
///   does not lose conversation context.
/// - #61: On restart, any recovered `streaming` message is marked `interrupted` with an explicit
///   user-visible `error` reason.
#[test]
fn issues_61_and_62_mid_turn_session_ref_and_restart_interruption_reason() {
    let home = make_temp_dir("agentsterm-rs-61-62");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
printf '{"type":"system","subtype":"init","session_id":"sess-midturn-62"}\n'
printf '{"type":"stream_event","session_id":"sess-midturn-62","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Working..."}}}\n'
sleep 10
"#,
    );

    let mut daemon1 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, created) = daemon1.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": home.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon1.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Start long task" })),
    );
    assert_eq!(st, 200);

    // Wait until sessionRef appears on disk in tabs.jsonl WHILE the turn is still streaming (#62).
    let tabs_index = home.join(".agents-term/agents_tabs/tabs.jsonl");
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut found_on_disk = false;
    while Instant::now() < deadline {
        if let Ok(raw) = fs::read_to_string(&tabs_index) {
            for line in raw.lines() {
                if let Ok(parsed) = serde_json::from_str::<Value>(line) {
                    if parsed["id"].as_str() == Some(tab_id.as_str())
                        && parsed["state"].as_str() == Some("open")
                        && parsed["sessionRef"]["value"].as_str() == Some("sess-midturn-62")
                    {
                        found_on_disk = true;
                        break;
                    }
                }
            }
            if found_on_disk {
                break;
            }
        }
        thread::sleep(Duration::from_millis(50));
    }
    assert!(
        found_on_disk,
        "sessionRef was not persisted to agents_tabs/tabs.jsonl mid-turn (#62)"
    );

    // Hard-kill daemon1 mid-turn and start daemon2 on the same HOME.
    daemon1.kill_sigkill();
    drop(daemon1);

    let daemon2 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, resp) = daemon2.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    assert_eq!(resp["tab"]["status"].as_str(), Some("idle"));
    assert_eq!(
        resp["tab"]["sessionRef"]["value"].as_str(),
        Some("sess-midturn-62"),
        "sessionRef should survive mid-turn crash (#62)"
    );
    let last_msg = resp["messages"].as_array().unwrap().last().unwrap();
    assert_eq!(last_msg["status"].as_str(), Some("interrupted"));
    let err_reason = last_msg["error"].as_str().unwrap_or("");
    assert!(
        err_reason.contains("daemon restarted"),
        "Expected explicit restart interruption reason (#61), got: {err_reason:?}"
    );

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn recently_closed_tab_can_be_revived_across_restart_with_history_and_session_ref() {
    let home = make_temp_dir("agentsterm-rs-revive");
    let app_home = home.join(".agents-term");
    let history = json!([
        { "id": "m1", "tabId": "tab_save", "role": "user", "text": "Fix login bug", "status": "complete" },
        { "id": "m2", "tabId": "tab_save", "role": "assistant", "text": "Fixed login bug.", "status": "complete" }
    ]);
    let open_tabs = vec![json!({
        "id": "tab_save",
        "title": "Claude · repo",
        "agent": "claude",
        "cwd": home.to_string_lossy(),
        "permissionMode": "full-access",
        "model": "sonnet",
        "systemPrompt": "Keep it short",
        "status": "idle",
        "sessionRef": { "kind": "claude", "value": "sess-revive-1" },
        "taskSummary": "Fix login bug",
        "lastMessagePreview": "Fixed login bug.",
        "queuedMessages": [],
        "createdAt": 1000,
        "updatedAt": 2000
    })];
    let mut messages_by_tab = serde_json::Map::new();
    messages_by_tab.insert("tab_save".to_string(), history.clone());
    seed_split_workspace(
        &app_home,
        Some("tab_save"),
        &open_tabs,
        &[],
        &messages_by_tab,
    );

    let daemon1 = TestDaemon::start(&home, None);
    let (st, del_body) = daemon1.api("DELETE", "/api/tabs/tab_save", None);
    assert_eq!(st, 200);
    assert_eq!(del_body["closedTab"]["id"].as_str(), Some("tab_save"));
    assert!(del_body["closedTab"]["closedAt"].as_i64().unwrap_or(0) > 0);
    assert!(del_body.get("closedTabs").is_none());
    assert_eq!(del_body["prunedTabIds"], json!([]));
    assert!(del_body["closedTab"].get("sessionRef").is_none());

    let (st, listing) = daemon1.api("GET", "/api/tabs", None);
    assert_eq!(st, 200);
    assert!(listing["tabs"].as_array().unwrap().is_empty());
    assert_eq!(listing["closedTabs"].as_array().unwrap().len(), 1);
    drop(daemon1);

    // Restart daemon and confirm the recently closed tab + history survived on disk.
    let daemon2 = TestDaemon::start(&home, None);
    let (st, closed_resp) = daemon2.api("GET", "/api/tabs/closed", None);
    assert_eq!(st, 200);
    assert_eq!(closed_resp["closedTabs"].as_array().unwrap().len(), 1);
    assert_eq!(
        closed_resp["closedTabs"][0]["id"].as_str(),
        Some("tab_save")
    );

    let (st, revived) = daemon2.api("POST", "/api/tabs/closed/tab_save/revive", Some(json!({})));
    assert_eq!(st, 200);
    assert_eq!(revived["tab"]["id"].as_str(), Some("tab_save"));
    assert!(revived["tab"].get("closedAt").is_none());
    assert_eq!(
        revived["tab"]["sessionRef"]["value"].as_str(),
        Some("sess-revive-1")
    );
    assert_eq!(revived["tab"]["model"].as_str(), Some("sonnet"));
    let assert_saved_history = |msgs: &Value| {
        let arr = msgs.as_array().unwrap();
        assert_eq!(arr.len(), 2);
        assert_eq!(arr[0]["id"], "m1");
        assert_eq!(arr[0]["tabId"], "tab_save");
        assert_eq!(arr[0]["role"], "user");
        assert_eq!(arr[0]["text"], "Fix login bug");
        assert_eq!(arr[0]["status"], "complete");
        assert_eq!(arr[1]["id"], "m2");
        assert_eq!(arr[1]["tabId"], "tab_save");
        assert_eq!(arr[1]["role"], "assistant");
        assert_eq!(arr[1]["text"], "Fixed login bug.");
        assert_eq!(arr[1]["status"], "complete");
    };
    assert_saved_history(&revived["messages"]);
    assert!(revived.get("closedTabs").is_none());

    let (st, transcript) = daemon2.api("GET", "/api/tabs/tab_save/messages", None);
    assert_eq!(st, 200);
    assert_saved_history(&transcript["messages"]);

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn closed_tab_retention_discards_after_one_day_and_beyond_last_50() {
    let home = make_temp_dir("agentsterm-rs-retention");
    let app_home = home.join(".agents-term");

    let now_ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_millis() as i64;
    let one_day_ms: i64 = 24 * 60 * 60 * 1000;

    let mut closed_tabs = Vec::new();
    let mut messages_by_tab = serde_json::Map::new();

    // Two expired tabs: 25 hours old and exactly 24 hours old.
    for (id, age_ms) in [
        ("expired_25h", one_day_ms + 3_600_000),
        ("expired_24h", one_day_ms),
    ] {
        closed_tabs.push(json!({
            "id": id,
            "title": id,
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "status": "idle",
            "closedAt": now_ms - age_ms,
        }));
        messages_by_tab.insert(
            id.to_string(),
            json!([{ "id": "m", "tabId": id, "role": "user", "text": "old" }]),
        );
    }

    // 55 recent closed tabs (closed 1..=55 minutes ago): only the 50 most recent survive.
    for i in 1..=55i64 {
        let id = format!("recent_{i:02}");
        closed_tabs.push(json!({
            "id": id,
            "title": format!("Recent {i}"),
            "agent": "agy",
            "cwd": home.to_string_lossy(),
            "status": "idle",
            "closedAt": now_ms - i * 60_000,
        }));
        messages_by_tab.insert(
            id.clone(),
            json!([{ "id": "m", "tabId": id, "role": "user", "text": "hi" }]),
        );
    }

    let open_tabs = vec![json!({
        "id": "open_1",
        "title": "Open 1",
        "agent": "shell",
        "cwd": home.to_string_lossy(),
        "status": "idle"
    })];
    seed_split_workspace(
        &app_home,
        Some("open_1"),
        &open_tabs,
        &closed_tabs,
        &messages_by_tab,
    );

    let daemon = TestDaemon::start(&home, None);
    let (st, closed_resp) = daemon.api("GET", "/api/tabs/closed", None);
    assert_eq!(st, 200);
    let arr = closed_resp["closedTabs"].as_array().unwrap();
    assert_eq!(arr.len(), 50);
    assert_eq!(arr[0]["id"].as_str(), Some("recent_01"));
    assert_eq!(arr[49]["id"].as_str(), Some("recent_50"));

    // Expired and >50 evicted tabs cannot be revived and had their per-tab folders purged from disk.
    let tabs_root = app_home.join("agents_tabs");
    for discarded in ["expired_25h", "expired_24h", "recent_51", "recent_55"] {
        let (rev_st, _) = daemon.api(
            "POST",
            &format!("/api/tabs/closed/{discarded}/revive"),
            Some(json!({})),
        );
        assert_eq!(rev_st, 404, "expected {discarded} to be discarded forever");
        assert!(
            !tabs_root.join(discarded).exists(),
            "expected per-tab folder for {discarded} to be deleted"
        );
    }
    assert!(tabs_root.join("recent_50/messages.json").is_file());

    // Closing one more open tab pushes recent_50 out beyond the last 50.
    let (st, del) = daemon.api("DELETE", "/api/tabs/open_1", None);
    assert_eq!(st, 200);
    assert!(del.get("closedTabs").is_none());
    assert_eq!(del["prunedTabIds"], json!(["recent_50"]));
    let (_, listing) = daemon.api("GET", "/api/tabs/closed", None);
    let updated_closed = listing["closedTabs"].as_array().unwrap();
    assert_eq!(updated_closed.len(), 50);
    assert_eq!(updated_closed[0]["id"].as_str(), Some("open_1"));
    assert_eq!(updated_closed[49]["id"].as_str(), Some("recent_49"));

    let (rev_st, _) = daemon.api("POST", "/api/tabs/closed/recent_50/revive", Some(json!({})));
    assert_eq!(rev_st, 404);

    // Wait for debounced save and confirm recent_50's per-tab directory was removed.
    let deadline = Instant::now() + Duration::from_secs(3);
    while tabs_root.join("recent_50").exists() && Instant::now() < deadline {
        thread::sleep(Duration::from_millis(50));
    }
    assert!(!tabs_root.join("recent_50").exists());

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn revive_closed_tab_respects_open_tab_limit_without_losing_closed_tab() {
    let home = make_temp_dir("agentsterm-rs-revive-limit");
    let app_home = home.join(".agents-term");

    let now_ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_millis() as i64;
    let open_tabs: Vec<_> = (1..=10)
        .map(|i| {
            json!({
                "id": format!("open_{i}"),
                "title": format!("Open {i}"),
                "agent": "shell",
                "cwd": home.to_string_lossy(),
                "status": "idle"
            })
        })
        .collect();
    let closed_tabs = vec![json!({
        "id": "closed_target",
        "title": "Accidental Close",
        "agent": "claude",
        "cwd": home.to_string_lossy(),
        "status": "idle",
        "closedAt": now_ms - 5_000
    })];
    let mut messages_by_tab = serde_json::Map::new();
    messages_by_tab.insert(
        "closed_target".to_string(),
        json!([{ "id": "m1", "tabId": "closed_target", "role": "user", "text": "Keep me" }]),
    );
    seed_split_workspace(
        &app_home,
        Some("open_1"),
        &open_tabs,
        &closed_tabs,
        &messages_by_tab,
    );

    let daemon = TestDaemon::start(&home, None);
    let (st, err_body) = daemon.api(
        "POST",
        "/api/tabs/closed/closed_target/revive",
        Some(json!({})),
    );
    assert_eq!(st, 409);
    assert!(err_body["error"].as_str().unwrap().contains("10 open tabs"));

    // Closed tab must still be preserved after a 409 rejection.
    let (st, closed_resp) = daemon.api("GET", "/api/tabs/closed", None);
    assert_eq!(st, 200);
    assert_eq!(closed_resp["closedTabs"].as_array().unwrap().len(), 1);
    assert_eq!(
        closed_resp["closedTabs"][0]["id"].as_str(),
        Some("closed_target")
    );

    // Close one open tab to make room, then revive succeeds.
    assert_eq!(daemon.api("DELETE", "/api/tabs/open_1", None).0, 200);
    let (st, revived) = daemon.api(
        "POST",
        "/api/tabs/closed/closed_target/revive",
        Some(json!({})),
    );
    assert_eq!(st, 200);
    assert_eq!(revived["tab"]["id"].as_str(), Some("closed_target"));
    assert_eq!(revived["messages"].as_array().unwrap().len(), 1);

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn work_done_padding_instruction_is_non_modifiable_and_token_marks_tab_done() {
    let home = make_temp_dir("agentsterm-rs-work-done");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
printf '%s\n---\n' "$*" >> "{}"
case "$*" in
  *"TURN_PROSE"*)
    printf '{{"type":"stream_event","session_id":"sess-wd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"All done. You can close this tab now."}}}}}}\n'
    ;;
  *"TURN_TOKEN"*)
    printf '{{"type":"stream_event","session_id":"sess-wd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Shipped cleanly!\\n\\n<this-work-is-"}}}}}}\n'
    printf '{{"type":"stream_event","session_id":"sess-wd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"done-172728>\\n"}}}}}}\n'
    ;;
  *"TURN_CODE"*)
    printf '{{"type":"stream_event","session_id":"sess-wd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Example:\\n```rust\\nconst T = \\"<this-work-is-done-172728>\\";\\n```\\nStill working."}}}}}}\n'
    ;;
esac
"#,
            args_log.display()
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": home.to_string_lossy(), "systemPrompt": "" })),
    );
    assert_eq!(st, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();
    assert!(created["tab"]["systemPrompt"].is_null());

    let wait_settled = |expected_msg_count: usize| -> Value {
        let deadline = Instant::now() + Duration::from_secs(6);
        loop {
            let (_, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
            let msgs = resp["messages"].as_array().unwrap();
            let status = resp["tab"]["status"].as_str().unwrap_or("");
            if msgs.len() >= expected_msg_count && status != "working" {
                return resp;
            }
            assert!(
                Instant::now() < deadline,
                "Tab did not settle: status={status} msgs={}",
                msgs.len()
            );
            thread::sleep(Duration::from_millis(50));
        }
    };

    // 1) Empty user systemPrompt still injects padding instruction; prose without token stays idle.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "TURN_PROSE" })),
    );
    assert_eq!(st, 200);
    let resp1 = wait_settled(2);
    assert_eq!(resp1["tab"]["status"].as_str(), Some("idle"));
    assert!(resp1["tab"]["systemPrompt"].is_null());
    let log1 = fs::read_to_string(&args_log).unwrap();
    assert!(
        log1.contains("<this-work-is-done-172728>"),
        "Expected non-modifiable padding instruction even when user systemPrompt is empty: {log1}"
    );

    // 2) Custom systemPrompt preserves user prompt + padding instruction; split token marks done & strips cleanly.
    let (st, patched) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "systemPrompt": "Be concise." })),
    );
    assert_eq!(st, 200);
    assert_eq!(patched["tab"]["systemPrompt"].as_str(), Some("Be concise."));

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "TURN_TOKEN" })),
    );
    assert_eq!(st, 200);
    let resp2 = wait_settled(4);
    assert_eq!(resp2["tab"]["status"].as_str(), Some("done"));
    assert_eq!(resp2["tab"]["statusDetail"].as_str(), Some("Task finished"));
    assert_eq!(
        resp2["tab"]["lastMessagePreview"].as_str(),
        Some("Shipped cleanly!")
    );
    let msg2 = resp2["messages"].as_array().unwrap().last().unwrap();
    assert_eq!(msg2["text"].as_str(), Some("Shipped cleanly!"));
    let log2 = fs::read_to_string(&args_log).unwrap();
    assert!(log2.contains("Be concise."));
    assert!(log2.contains("<this-work-is-done-172728>"));
    assert!(log2.contains("docs/agents_debugging_tips.md"));

    // 3) Token inside fenced code block is preserved verbatim and does not mark tab done.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "TURN_CODE" })),
    );
    assert_eq!(st, 200);
    let resp3 = wait_settled(6);
    assert_eq!(resp3["tab"]["status"].as_str(), Some("idle"));
    let msg3 = resp3["messages"].as_array().unwrap().last().unwrap();
    let msg3_text = msg3["text"].as_str().unwrap_or("");
    assert!(
        msg3_text.contains("<this-work-is-done-172728>"),
        "Expected token inside code block to be preserved: {msg3_text}"
    );

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn agent_usage_endpoint_returns_parsed_usage_and_errors() {
    let home = make_temp_dir("agentsterm-usage");
    // `resolve_system_binary("curl")` searches `/usr/bin` before user dirs when system dirs are
    // on PATH, so run the test daemon with an isolated PATH containing only the mock `curl`.
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();

    // Write fake credentials for agy, claude, and codex.
    let agy_dir = home.join(".gemini/antigravity-cli");
    fs::create_dir_all(&agy_dir).unwrap();
    fs::write(
        agy_dir.join("antigravity-oauth-token"),
        r#"{"token":{"access_token":"fake-agy-token"}}"#,
    )
    .unwrap();

    let claude_dir = home.join(".claude");
    fs::create_dir_all(&claude_dir).unwrap();
    fs::write(
        claude_dir.join(".credentials.json"),
        r#"{"claudeAiOauth":{"accessToken":"fake-claude-token","subscriptionType":"max"}}"#,
    )
    .unwrap();

    let codex_dir = home.join(".codex");
    fs::create_dir_all(&codex_dir).unwrap();
    fs::write(
        codex_dir.join("auth.json"),
        r#"{"tokens":{"access_token":"fake-codex-token","account_id":"acct-1"}}"#,
    )
    .unwrap();

    // Fake curl that inspects the URL argument and returns mock JSON + HTTP 200.
    let fake_curl = fake_bin.join("curl");
    write_exec(
        &fake_curl,
        r#"#!/bin/sh
export PATH="/usr/bin:/bin"
cat >/dev/null
URL=""
for arg in "$@"; do
  case "$arg" in
    https://*) URL="$arg" ;;
  esac
done
case "$URL" in
  *fetchAvailableModels*)
    printf '%s\n200' '{"models":{"claude-opus-5-5-high":{"displayName":"Claude Opus 5.5 (High)","quotaInfo":{"remainingFraction":0.85,"resetTime":"2026-11-26T05:59:04Z"}},"gemini-3-flash":{"displayName":"Gemini 3 Flash","quotaInfo":{"remainingFraction":0.7,"resetTime":"2026-11-26T03:34:04Z"}}}}'
    ;;
  *api.anthropic.com/api/oauth/usage*)
    printf '%s\n200' '{"limits":[{"kind":"session","percent":15,"resets_at":"2026-11-26T05:00:00Z","scope":null},{"kind":"weekly_all","percent":22,"resets_at":"2026-11-30T01:59:59Z","scope":null}]}'
    ;;
  *chatgpt.com/backend-api/wham/usage*)
    printf '%s\n200' '{"plan_type":"pro","rate_limit":{"primary_window":{"used_percent":4,"limit_window_seconds":604800,"reset_at":1796238718}}}'
    ;;
  *)
    printf '%s\n404' '{"error":"unknown url"}'
    ;;
esac
"#,
    );

    let daemon = TestDaemon::start_with_isolated_path(&home, &fake_bin);

    // 1) agy usage
    let (st, agy) = daemon.api("GET", "/api/agents/agy/usage", None);
    assert_eq!(st, 200);
    assert_eq!(agy["agent"].as_str(), Some("agy"));
    assert!(agy["error"].is_null());
    let agy_items = agy["items"].as_array().unwrap();
    assert_eq!(agy_items.len(), 2);
    assert_eq!(agy_items[0]["label"].as_str(), Some("Gemini 3 Flash"));
    assert_eq!(agy_items[0]["remainingPercent"].as_f64(), Some(70.0));
    assert_eq!(agy_items[1]["label"].as_str(), Some("Claude Opus 5.5"));
    assert_eq!(agy_items[1]["remainingPercent"].as_f64(), Some(85.0));

    // 2) claude usage
    let (st, claude) = daemon.api("GET", "/api/agents/claude/usage", None);
    assert_eq!(st, 200);
    assert_eq!(claude["agent"].as_str(), Some("claude"));
    assert_eq!(claude["plan"].as_str(), Some("max"));
    let claude_items = claude["items"].as_array().unwrap();
    assert_eq!(claude_items.len(), 2);
    assert_eq!(claude_items[0]["label"].as_str(), Some("5-hour session"));
    assert_eq!(claude_items[0]["remainingPercent"].as_f64(), Some(85.0));
    assert_eq!(claude_items[1]["label"].as_str(), Some("Weekly limit"));
    assert_eq!(claude_items[1]["remainingPercent"].as_f64(), Some(78.0));

    // 3) codex usage
    let (st, codex) = daemon.api("GET", "/api/agents/codex/usage", None);
    assert_eq!(st, 200);
    assert_eq!(codex["agent"].as_str(), Some("codex"));
    assert_eq!(codex["plan"].as_str(), Some("pro"));
    let codex_items = codex["items"].as_array().unwrap();
    assert_eq!(codex_items.len(), 1);
    assert_eq!(codex_items[0]["label"].as_str(), Some("Weekly limit"));
    assert_eq!(codex_items[0]["remainingPercent"].as_f64(), Some(96.0));

    // 4) shell returns clear unsupported error
    let (st, shell) = daemon.api("GET", "/api/agents/shell/usage", None);
    assert_eq!(st, 200);
    assert!(shell["error"]
        .as_str()
        .unwrap_or("")
        .contains("not supported"));

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn daemon_lock_prevents_concurrent_instances_and_releases_on_exit() {
    let home = make_temp_dir("agentsterm-lock-home");
    let custom_app_home = home.join("custom-agents-term");

    let daemon1 = TestDaemon::start_with_app_home(&home, Some(&custom_app_home), None);
    assert!(
        !home.join(".agents-term").exists(),
        "AGENTSTERM_HOME override should not touch ~/.agents-term"
    );
    let lock_path = custom_app_home.join("daemon.lock");
    assert!(lock_path.is_file());
    assert_eq!(
        fs::metadata(&lock_path).unwrap().permissions().mode() & 0o777,
        0o600
    );

    // Starting a second daemon on the same AGENTSTERM_HOME must fail fast on daemon.lock.
    let second_port = free_port();
    let dup = Command::new(bin_path())
        .args([
            "serve",
            "--host",
            "127.0.0.1",
            "--port",
            &second_port.to_string(),
        ])
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", &custom_app_home)
        .output()
        .unwrap();
    assert_eq!(dup.status.code(), Some(1));
    let stderr = String::from_utf8_lossy(&dup.stderr);
    assert!(
        stderr.contains("daemon.lock"),
        "Expected daemon.lock error message, got: {stderr}"
    );

    // Original daemon remains healthy.
    let (st, _) = daemon1.api("GET", "/api/info", None);
    assert_eq!(st, 200);

    // Once daemon1 exits, a fresh daemon acquires the lock cleanly.
    drop(daemon1);
    let daemon2 = TestDaemon::start_with_app_home(&home, Some(&custom_app_home), None);
    let (st, _) = daemon2.api("GET", "/api/info", None);
    assert_eq!(st, 200);

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn split_per_tab_storage_rewrites_only_dirty_tab_and_cleans_orphans() {
    let home = make_temp_dir("agentsterm-split-store");
    let custom_app_home = home.join("state-root");
    let orphan_dir = custom_app_home.join("agents_tabs/orphan_stale_tab");
    fs::create_dir_all(&orphan_dir).unwrap();
    fs::write(orphan_dir.join("messages.json"), "[]").unwrap();
    seed_split_workspace(&custom_app_home, None, &[], &[], &serde_json::Map::new());

    let daemon = TestDaemon::start_with_app_home(&home, Some(&custom_app_home), None);

    // Orphaned per-tab directory should be cleaned up on startup.
    assert!(
        !orphan_dir.exists(),
        "Orphaned tab directory should be pruned during startup recovery"
    );

    assert_eq!(
        fs::read(custom_app_home.join("docs/agents_debugging_tips.md")).unwrap(),
        include_bytes!("../../docs/agents_debugging_tips.md").as_slice()
    );

    // Verify /api/info exposes protocolVersion/commit/buildHash/runtime and custom system prompt.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(info["protocolVersion"].as_u64(), Some(1));
    assert_eq!(info["runtime"].as_str(), Some("rust"));
    assert!(!info["commit"].as_str().unwrap_or("").is_empty());
    assert!(!info["buildHash"].as_str().unwrap_or("").is_empty());
    let sp = info["defaultSystemPrompt"].as_str().unwrap_or("");
    assert!(sp.contains(
        &custom_app_home
            .join("live-debugging.md")
            .display()
            .to_string()
    ));
    assert!(sp.contains(
        &custom_app_home
            .join("debug-dumps/latest")
            .display()
            .to_string()
    ));

    // Create two tabs and run a shell turn in each so both have messages.json on disk.
    let (st, t1) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "title": "Tab A" })),
    );
    assert_eq!(st, 200);
    let tab_a = t1["tab"]["id"].as_str().unwrap().to_string();
    let (st, t2) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "title": "Tab B" })),
    );
    assert_eq!(st, 200);
    let tab_b = t2["tab"]["id"].as_str().unwrap().to_string();

    for (tid, marker) in [(&tab_a, "ALPHA"), (&tab_b, "BETA")] {
        assert_eq!(
            daemon
                .api(
                    "POST",
                    &format!("/api/tabs/{tid}/messages"),
                    Some(json!({ "text": format!("echo {marker}") }))
                )
                .0,
            200
        );
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            let (_, resp) = daemon.api("GET", &format!("/api/tabs/{tid}/messages"), None);
            if resp["tab"]["status"].as_str() == Some("idle")
                && resp["messages"].as_array().map(|a| a.len()).unwrap_or(0) >= 2
            {
                break;
            }
            assert!(Instant::now() < deadline, "Tab {tid} did not settle");
            thread::sleep(Duration::from_millis(50));
        }
    }

    let tabs_root = custom_app_home.join("agents_tabs");
    let tab_a_msgs = tabs_root.join(&tab_a).join("messages.json");
    let tab_b_msgs = tabs_root.join(&tab_b).join("messages.json");
    let ws_file = tabs_root.join("workspace.json");
    let index_file = tabs_root.join("tabs.jsonl");

    // Store writes are debounced asynchronously, so wait for the persisted files to settle on disk.
    let wait_for_persisted_messages = |path: &Path, min_count: usize, expected_text: &str| {
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            if let Ok(raw) = fs::read_to_string(path) {
                if let Ok(Value::Array(msgs)) = serde_json::from_str::<Value>(&raw) {
                    let last_complete = msgs
                        .last()
                        .and_then(|m| m.get("status"))
                        .and_then(Value::as_str)
                        == Some("complete");
                    if msgs.len() >= min_count && last_complete && raw.contains(expected_text) {
                        return;
                    }
                }
            }
            assert!(
                Instant::now() < deadline,
                "Timed out waiting for {} to flush at least {} messages containing {}",
                path.display(),
                min_count,
                expected_text
            );
            thread::sleep(Duration::from_millis(25));
        }
    };
    wait_for_persisted_messages(&tab_a_msgs, 2, "ALPHA");
    wait_for_persisted_messages(&tab_b_msgs, 2, "BETA");
    let index_deadline = Instant::now() + Duration::from_secs(5);
    while !ws_file.is_file() || !index_file.is_file() {
        assert!(
            Instant::now() < index_deadline,
            "workspace.json or tabs.jsonl did not flush"
        );
        thread::sleep(Duration::from_millis(25));
    }
    assert!(ws_file.is_file());
    assert!(index_file.is_file());
    assert!(tab_a_msgs.is_file());
    assert!(tab_b_msgs.is_file());
    assert!(!custom_app_home.join("state.json").exists());

    // Check permissions: 0700 on agents_tabs & <tab_id>, 0600 on workspace.json, tabs.jsonl, messages.json.
    assert_eq!(
        fs::metadata(&tabs_root).unwrap().permissions().mode() & 0o777,
        0o700
    );
    assert_eq!(
        fs::metadata(tabs_root.join(&tab_a))
            .unwrap()
            .permissions()
            .mode()
            & 0o777,
        0o700
    );
    assert_eq!(
        fs::metadata(&ws_file).unwrap().permissions().mode() & 0o777,
        0o600
    );
    assert_eq!(
        fs::metadata(&index_file).unwrap().permissions().mode() & 0o777,
        0o600
    );
    assert_eq!(
        fs::metadata(&tab_a_msgs).unwrap().permissions().mode() & 0o777,
        0o600
    );

    let ws_json: Value = serde_json::from_str(&fs::read_to_string(&ws_file).unwrap()).unwrap();
    assert_eq!(ws_json["schemaVersion"].as_u64(), Some(1));
    assert_eq!(ws_json["activeTabId"].as_str(), Some(tab_b.as_str()));

    // Updating Tab B must NOT rewrite Tab A's messages.json or workspace.json (atomic rename
    // would change inode). Keep pre-update files open across the rename so freed inodes aren't
    // reused.
    let tab_a_file_before = fs::File::open(&tab_a_msgs).unwrap();
    let tab_b_file_before = fs::File::open(&tab_b_msgs).unwrap();
    let ws_file_before = fs::File::open(&ws_file).unwrap();
    let tab_a_ino_before = tab_a_file_before.metadata().unwrap().ino();
    let tab_b_ino_before = tab_b_file_before.metadata().unwrap().ino();
    let ws_ino_before = ws_file_before.metadata().unwrap().ino();

    assert_eq!(
        daemon
            .api(
                "POST",
                &format!("/api/tabs/{tab_b}/messages"),
                Some(json!({ "text": "echo BETA_2" }))
            )
            .0,
        200
    );
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let (_, resp) = daemon.api("GET", &format!("/api/tabs/{tab_b}/messages"), None);
        if resp["tab"]["status"].as_str() == Some("idle")
            && resp["messages"].as_array().map(|a| a.len()).unwrap_or(0) >= 4
        {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "Tab B second turn did not settle"
        );
        thread::sleep(Duration::from_millis(50));
    }
    wait_for_persisted_messages(&tab_b_msgs, 4, "BETA_2");

    assert_eq!(
        fs::metadata(&tab_a_msgs).unwrap().ino(),
        tab_a_ino_before,
        "Streaming updates in Tab B must not rewrite Tab A's messages.json"
    );
    assert_ne!(
        fs::metadata(&tab_b_msgs).unwrap().ino(),
        tab_b_ino_before,
        "Tab B's messages.json should have been atomically replaced"
    );
    assert_eq!(
        fs::metadata(&ws_file).unwrap().ino(),
        ws_ino_before,
        "Streaming updates in Tab B must not rewrite workspace.json"
    );
    let raw_b_msgs = fs::read_to_string(&tab_b_msgs).unwrap();
    assert_eq!(
        raw_b_msgs.trim_end().lines().count(),
        1,
        "messages.json should be written as compact single-line JSON"
    );
    drop(tab_a_file_before);
    drop(tab_b_file_before);
    drop(ws_file_before);

    // Closing Tab A marks it state=closed in tabs.jsonl while keeping its messages.json for revive.
    assert_eq!(
        daemon.api("DELETE", &format!("/api/tabs/{tab_a}"), None).0,
        200
    );
    drop(daemon);

    let lines: Vec<Value> = fs::read_to_string(&index_file)
        .unwrap()
        .lines()
        .filter(|l| !l.trim().is_empty())
        .map(|l| serde_json::from_str(l).unwrap())
        .collect();
    let rec_a = lines
        .iter()
        .find(|v| v["id"].as_str() == Some(&tab_a))
        .unwrap();
    let rec_b = lines
        .iter()
        .find(|v| v["id"].as_str() == Some(&tab_b))
        .unwrap();
    assert_eq!(rec_a["state"].as_str(), Some("closed"));
    assert!(rec_a["closedAt"].as_i64().unwrap_or(0) > 0);
    assert_eq!(rec_b["state"].as_str(), Some("open"));
    assert!(rec_b.get("closedAt").is_none());
    assert!(tab_a_msgs.is_file());

    let _ = fs::remove_dir_all(&home);
}

/// A minimal valid-looking PNG: the signature followed by filler bytes.
fn fake_png(fill: u8, len: usize) -> Vec<u8> {
    let mut bytes = b"\x89PNG\r\n\x1a\n".to_vec();
    bytes.resize(len.max(bytes.len()), fill);
    bytes
}

/// A fake `claude` that records its arguments and answers with one line of text. A prompt
/// containing `SLOW_TURN` keeps the turn running long enough to queue messages behind it.
fn write_fake_claude(fake_bin: &Path, args_log: &Path) {
    fs::create_dir_all(fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
printf '%s\n---\n' "$*" >> "{}"
case "$*" in
  *"SLOW_TURN"*) sleep 2 ;;
esac
printf '{{"type":"stream_event","session_id":"sess-att","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"I see it."}}}}}}\n'
"#,
            args_log.display()
        ),
    );
}

#[test]
fn image_attachments_are_validated_and_stored_privately_in_the_tab_folder() {
    let home = make_temp_dir("agentsterm-rs-att-upload");
    let daemon = TestDaemon::start(&home, None);

    // The app reads the limits from /api/info, and hides the attach button without them.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(
        info["attachments"]["maxBytes"].as_u64(),
        Some(8 * 1024 * 1024)
    );
    assert_eq!(info["attachments"]["maxPerMessage"].as_u64(), Some(8));
    assert!(info["attachments"]["mimeTypes"]
        .as_array()
        .unwrap()
        .contains(&json!("image/png")));

    let tab_id = daemon.create_tab("claude", &home);
    let png = fake_png(7, 4096);
    let (st, uploaded) = daemon.upload_image(&tab_id, &png);
    assert_eq!(st, 200, "{uploaded}");
    let att = &uploaded["attachment"];
    let att_id = att["id"].as_str().unwrap();
    assert!(att_id.starts_with("att_"));
    assert_eq!(att["mimeType"].as_str(), Some("image/png"));
    assert_eq!(att["bytes"].as_u64(), Some(4096));

    // Stored under ~/.agents-term/agents_tabs/<tabId>/attachments/, readable by the owner only.
    let dir = home
        .join(".agents-term")
        .join("agents_tabs")
        .join(&tab_id)
        .join("attachments");
    let stored = dir.join(format!("{att_id}.png"));
    assert_eq!(
        att["path"].as_str(),
        Some(stored.to_string_lossy().as_ref())
    );
    assert_eq!(fs::read(&stored).unwrap(), png);
    assert_eq!(fs::metadata(&stored).unwrap().mode() & 0o777, 0o600);
    assert_eq!(fs::metadata(&dir).unwrap().mode() & 0o777, 0o700);

    // The transcript downloads it back with the right type.
    let path = format!("/api/tabs/{tab_id}/attachments/{att_id}");
    let (st, head, body) = daemon.api_raw("GET", &path, Some(&daemon.token), None);
    assert_eq!(st, 200);
    assert!(head.contains("content-type: image/png"), "{head}");
    assert_eq!(body, png);
    let (st, _, _) = daemon.api_raw("GET", &path, None, None);
    assert_eq!(st, 401, "downloads need the bearer token");
    let (st, _, _) = daemon.api_raw("GET", &path, Some("wrong"), None);
    assert_eq!(st, 401);
    for missing in ["att_00", "att_..%2F..%2Fconfig", "config.json"] {
        let (st, _, _) = daemon.api_raw(
            "GET",
            &format!("/api/tabs/{tab_id}/attachments/{missing}"),
            Some(&daemon.token),
            None,
        );
        assert_eq!(st, 404, "{missing}");
    }

    // A JPEG keeps its own type; the type is read from the bytes, not claimed by the client.
    let (st, jpeg) = daemon.upload_image(&tab_id, b"\xff\xd8\xff\xe0JFIF-ish");
    assert_eq!(st, 200);
    assert_eq!(jpeg["attachment"]["mimeType"].as_str(), Some("image/jpeg"));
    assert!(jpeg["attachment"]["name"]
        .as_str()
        .unwrap()
        .ends_with(".jpg"));

    // Rejections.
    let (st, err) = daemon.upload_image(&tab_id, b"#!/bin/sh\necho not an image\n");
    assert_eq!(st, 415, "{err}");
    assert!(err["error"]
        .as_str()
        .unwrap()
        .contains("Unsupported image format"));
    let (st, _) = daemon.upload_image(&tab_id, b"");
    assert_eq!(st, 400);
    let (st, err) = daemon.upload_image(&tab_id, &fake_png(1, 8 * 1024 * 1024 + 1));
    assert_eq!(st, 413, "{err}");
    assert!(err["error"].as_str().unwrap().contains("8 MB"));
    let (st, _) = daemon.upload_image(&tab_id, &fake_png(1, 8 * 1024 * 1024));
    assert_eq!(st, 200, "an image of exactly the limit is accepted");
    let (st, _) = daemon.upload_image("tab_missing", &png);
    assert_eq!(st, 404);
    let (st, _, _) = daemon.api_raw(
        "POST",
        &format!("/api/tabs/{tab_id}/attachments"),
        None,
        Some(&png),
    );
    assert_eq!(st, 401);

    // Shell tabs run commands, so they take no images.
    let shell_id = daemon.create_tab("shell", &home);
    let (st, err) = daemon.upload_image(&shell_id, &png);
    assert_eq!(st, 400, "{err}");
    let (st, err) = daemon.api(
        "POST",
        &format!("/api/tabs/{shell_id}/messages"),
        Some(json!({ "text": "echo hi", "attachments": [att_id] })),
    );
    assert_eq!(st, 400, "an attachment of another tab is not found: {err}");

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn message_with_images_hands_the_file_paths_to_the_agent_and_survives_restart() {
    let home = make_temp_dir("agentsterm-rs-att-send");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    write_fake_claude(&fake_bin, &args_log);

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let messages_path = format!("/api/tabs/{tab_id}/messages");

    // Old app builds send text only: no attachments field appears and the prompt is untouched.
    let (st, sent) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "PLAIN_TURN" })),
    );
    assert_eq!(st, 200);
    assert!(sent["userMessage"].get("attachments").is_none());
    daemon.wait_settled(&tab_id, 2);
    let log = fs::read_to_string(&args_log).unwrap();
    assert!(!log.contains("--add-dir"), "{log}");
    assert!(!log.contains("attached"), "{log}");

    let (_, first) = daemon.upload_image(&tab_id, &fake_png(1, 512));
    let (_, second) = daemon.upload_image(&tab_id, &fake_png(2, 1024));
    let first_id = first["attachment"]["id"].as_str().unwrap().to_string();
    let second_id = second["attachment"]["id"].as_str().unwrap().to_string();
    let first_path = first["attachment"]["path"].as_str().unwrap().to_string();
    let second_path = second["attachment"]["path"].as_str().unwrap().to_string();

    // Unknown ids are refused rather than silently dropped, and nothing is sent.
    let (st, err) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "look", "attachments": [first_id, "att_ffff"] })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(err["error"].as_str().unwrap().contains("att_ffff"));
    let too_many: Vec<String> = (0..9)
        .map(|i| {
            let (_, up) = daemon.upload_image(&tab_id, &fake_png(i, 64));
            up["attachment"]["id"].as_str().unwrap().to_string()
        })
        .collect();
    let (st, err) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "look", "attachments": too_many })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(err["error"].as_str().unwrap().contains("at most 8"));
    let (_, unchanged) = daemon.api("GET", &messages_path, None);
    assert_eq!(unchanged["messages"].as_array().unwrap().len(), 2);

    // Text plus two images.
    let (st, sent) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "What is wrong in these?", "attachments": [first_id, second_id] })),
    );
    assert_eq!(st, 200, "{sent}");
    let user_atts = sent["userMessage"]["attachments"].as_array().unwrap();
    assert_eq!(user_atts.len(), 2);
    assert_eq!(user_atts[0]["id"].as_str(), Some(first_id.as_str()));
    assert_eq!(user_atts[1]["mimeType"].as_str(), Some("image/png"));
    assert_eq!(
        sent["userMessage"]["text"].as_str(),
        Some("What is wrong in these?"),
        "the transcript keeps the text the user typed, without the file paths"
    );
    daemon.wait_settled(&tab_id, 4);
    let log = fs::read_to_string(&args_log).unwrap();
    let turn = log.split("\n---\n").nth(1).unwrap();
    assert!(turn.contains("What is wrong in these?"), "{turn}");
    assert!(turn.contains(&format!("- {first_path}")), "{turn}");
    assert!(turn.contains(&format!("- {second_path}")), "{turn}");
    let att_dir = Path::new(&first_path).parent().unwrap();
    assert!(
        turn.contains(&format!("--add-dir={}", att_dir.display())),
        "the agent is given read access to the attachment folder: {turn}"
    );

    // Images only, no text.
    let (_, third) = daemon.upload_image(&tab_id, &fake_png(3, 256));
    let third_id = third["attachment"]["id"].as_str().unwrap().to_string();
    let third_path = third["attachment"]["path"].as_str().unwrap().to_string();
    let (st, sent) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "", "attachments": [third_id] })),
    );
    assert_eq!(st, 200, "{sent}");
    assert_eq!(sent["userMessage"]["text"].as_str(), Some(""));
    daemon.wait_settled(&tab_id, 6);
    let log = fs::read_to_string(&args_log).unwrap();
    let turn = log.split("\n---\n").nth(2).unwrap();
    assert!(turn.contains(&format!("- {third_path}")), "{turn}");

    // A message with neither text nor images is still refused.
    let (st, _) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "  ", "attachments": [] })),
    );
    assert_eq!(st, 400);

    // After a daemon restart the transcript still lists the images and can download them.
    drop(daemon);
    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let (st, reloaded) = daemon.api("GET", &messages_path, None);
    assert_eq!(st, 200);
    let msgs = reloaded["messages"].as_array().unwrap();
    assert_eq!(msgs.len(), 6);
    assert_eq!(msgs[2]["attachments"].as_array().unwrap().len(), 2);
    assert_eq!(
        msgs[4]["attachments"][0]["id"].as_str(),
        Some(third_id.as_str())
    );
    let (st, _, body) = daemon.api_raw(
        "GET",
        &format!("/api/tabs/{tab_id}/attachments/{second_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(body, fake_png(2, 1024));

    // Closing the tab keeps its images (it can be revived); they go when the tab is purged.
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    assert!(Path::new(&first_path).exists());
    let (st, _) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200);
    let (st, _, _) = daemon.api_raw(
        "GET",
        &format!("/api/tabs/{tab_id}/attachments/{first_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 200);

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn queued_messages_keep_their_images_and_removed_ones_delete_them() {
    let home = make_temp_dir("agentsterm-rs-att-queue");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    write_fake_claude(&fake_bin, &args_log);

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let messages_path = format!("/api/tabs/{tab_id}/messages");

    let (st, _) = daemon.api("POST", &messages_path, Some(json!({ "text": "SLOW_TURN" })));
    assert_eq!(st, 200);

    let upload = |fill: u8| -> (String, String) {
        let (st, up) = daemon.upload_image(&tab_id, &fake_png(fill, 128));
        assert_eq!(st, 200);
        (
            up["attachment"]["id"].as_str().unwrap().to_string(),
            up["attachment"]["path"].as_str().unwrap().to_string(),
        )
    };
    let (dropped_id, dropped_path) = upload(1);
    let (kept_id, kept_path) = upload(2);
    let (image_only_id, image_only_path) = upload(3);

    // While the agent is busy, messages with images are queued with their images.
    let (st, queued) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "never mind this one", "attachments": [dropped_id] })),
    );
    assert_eq!(st, 200, "{queued}");
    assert_eq!(queued["queued"].as_bool(), Some(true));
    let dropped_queue_id = queued["queuedMessage"]["id"].as_str().unwrap().to_string();
    assert_eq!(
        queued["queuedMessage"]["attachments"][0]["id"].as_str(),
        Some(dropped_id.as_str())
    );
    let (st, _) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "QUEUED_WITH_IMAGE", "attachments": [kept_id] })),
    );
    assert_eq!(st, 200);
    let (st, queued) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "", "attachments": [image_only_id] })),
    );
    assert_eq!(st, 200, "{queued}");
    assert_eq!(queued["tab"]["queuedMessages"].as_array().unwrap().len(), 3);

    // Removing a queued message deletes the images that will now never be sent.
    assert!(Path::new(&dropped_path).exists());
    let (st, removed) = daemon.api(
        "DELETE",
        &format!("/api/tabs/{tab_id}/queue/{dropped_queue_id}"),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(
        removed["tab"]["queuedMessages"].as_array().unwrap().len(),
        2
    );
    assert!(!Path::new(&dropped_path).exists());
    assert!(Path::new(&kept_path).exists());

    // When the running turn ends, the queue runs as one turn carrying every image.
    let settled = daemon.wait_settled(&tab_id, 4);
    assert!(settled["tab"]["queuedMessages"]
        .as_array()
        .unwrap()
        .is_empty());
    let msgs = settled["messages"].as_array().unwrap();
    assert_eq!(msgs[2]["role"].as_str(), Some("user"));
    assert_eq!(msgs[2]["text"].as_str(), Some("QUEUED_WITH_IMAGE"));
    let ids: Vec<&str> = msgs[2]["attachments"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|a| a["id"].as_str())
        .collect();
    assert_eq!(ids, vec![kept_id.as_str(), image_only_id.as_str()]);
    let log = fs::read_to_string(&args_log).unwrap();
    let turn = log.split("\n---\n").nth(1).unwrap();
    assert!(turn.contains("QUEUED_WITH_IMAGE"), "{turn}");
    assert!(turn.contains(&format!("- {kept_path}")), "{turn}");
    assert!(turn.contains(&format!("- {image_only_path}")), "{turn}");
    assert!(!turn.contains(&dropped_path), "{turn}");

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn full_access_permission_denials_do_not_mark_tab_blocked() {
    let home = make_temp_dir("agentsterm-rs-full-access-denials");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
printf '{"type":"result","session_id":"sess-deny","subtype":"success","is_error":false,"result":"Tool call was denied by settings.","permission_denials":[{"tool_name":"Bash","tool_input":{"description":"Download rustup","command":"curl https://sh.rustup.rs"}}]}\n'
"#,
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));

    // 1) Restricted ("default") tab: denial marks the tab blocked waiting for approval.
    let (st, created_default) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "permissionMode": "default",
        })),
    );
    assert_eq!(st, 200, "{created_default}");
    let default_tab = created_default["tab"]["id"].as_str().unwrap().to_string();
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{default_tab}/messages"),
        Some(json!({ "text": "install rust" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&default_tab, 2);
    assert_eq!(settled["tab"]["status"].as_str(), Some("blocked"));
    assert_eq!(
        settled["tab"]["statusDetail"].as_str(),
        Some("Waiting for approval")
    );
    let default_msg = &settled["messages"].as_array().unwrap()[1];
    assert_eq!(default_msg["permissionMode"].as_str(), Some("default"));
    assert_eq!(default_msg["deniedActions"].as_array().unwrap().len(), 1);

    // 2) Single-turn overridePermissionMode="full-access": records permissionMode="full-access"
    //    and leaves the tab idle instead of "blocked" even when the CLI's own deny rules reject it.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{default_tab}/messages"),
        Some(json!({ "text": "install rust", "overridePermissionMode": "full-access" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&default_tab, 4);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    assert!(settled["tab"]["statusDetail"].is_null());
    let override_msg = &settled["messages"].as_array().unwrap()[3];
    assert_eq!(override_msg["permissionMode"].as_str(), Some("full-access"));
    assert_eq!(override_msg["deniedActions"].as_array().unwrap().len(), 1);

    // 3) Tab configured with full-access: preserves deniedActions without marking the tab blocked.
    let (st, created_full) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "permissionMode": "full-access",
        })),
    );
    assert_eq!(st, 200, "{created_full}");
    let full_tab = created_full["tab"]["id"].as_str().unwrap().to_string();
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{full_tab}/messages"),
        Some(json!({ "text": "install rust" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&full_tab, 2);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    assert!(settled["tab"]["statusDetail"].is_null());
    let full_msg = &settled["messages"].as_array().unwrap()[1];
    assert_eq!(full_msg["permissionMode"].as_str(), Some("full-access"));
    assert_eq!(full_msg["deniedActions"].as_array().unwrap().len(), 1);

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn issue_49_shell_cwd_tilde_expansion_validation_and_no_home_fallback() {
    let home = make_temp_dir("agentsterm-rs-49");
    let project = home.join("project");
    fs::create_dir_all(&project).unwrap();
    let plain_file = home.join("not-a-dir.txt");
    fs::write(&plain_file, "hello").unwrap();

    let daemon = TestDaemon::start(&home, None);

    // Missing absolute path fails POST /api/tabs with 400.
    let missing_abs = home.join("does-not-exist-49");
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "cwd": missing_abs.to_string_lossy() })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(
        err["error"]
            .as_str()
            .unwrap_or("")
            .contains(&missing_abs.display().to_string()),
        "expected missing path in error: {err}"
    );

    // Missing ~/path expands ~ and fails POST /api/tabs with 400.
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "cwd": "~/missing-sub" })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(
        err["error"]
            .as_str()
            .unwrap_or("")
            .contains(&home.join("missing-sub").display().to_string()),
        "expected expanded path in error: {err}"
    );

    // Existing file (not a directory) fails POST /api/tabs with 400.
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "cwd": plain_file.to_string_lossy() })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(
        err["error"]
            .as_str()
            .unwrap_or("")
            .contains(&plain_file.display().to_string()),
        "expected file path in error: {err}"
    );

    // Existing ~/project expands against HOME and executes inside <home>/project.
    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "cwd": "~/project" })),
    );
    assert_eq!(st, 200, "{created}");
    assert_eq!(
        created["tab"]["cwd"].as_str(),
        Some(project.to_string_lossy().as_ref())
    );
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "pwd" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&tab_id, 2);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    let msg1 = &settled["messages"].as_array().unwrap()[1];
    assert_eq!(msg1["exitCode"].as_i64(), Some(0));
    assert!(
        msg1["text"]
            .as_str()
            .unwrap_or("")
            .contains(project.to_string_lossy().as_ref()),
        "Expected pwd output to contain {}, got: {:?}",
        project.display(),
        msg1["text"]
    );

    // Removing the directory after tab creation fails the turn with an actionable error
    // naming the path and never silently falls back to or overwrites cwd with $HOME.
    fs::remove_dir_all(&project).unwrap();
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "pwd" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&tab_id, 4);
    assert_eq!(settled["tab"]["status"].as_str(), Some("error"));
    assert_eq!(
        settled["tab"]["cwd"].as_str(),
        Some(project.to_string_lossy().as_ref()),
        "tab.cwd must not be overwritten with $HOME on missing cwd"
    );
    let msg2 = &settled["messages"].as_array().unwrap()[3];
    assert_eq!(msg2["status"].as_str(), Some("error"));
    assert!(
        msg2["error"]
            .as_str()
            .unwrap_or("")
            .contains(&project.display().to_string()),
        "expected missing cwd path in turn error: {msg2}"
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn issue_50_shell_exit_codes_and_no_empty_code_blocks() {
    let home = make_temp_dir("agentsterm-rs-50");
    let daemon = TestDaemon::start(&home, None);
    let tab_id = daemon.create_tab("shell", &home);
    let msgs_path = format!("/api/tabs/{tab_id}/messages");

    // 1) Silent exit-0 command (`true`): exitCode 0, status complete, error null, empty text.
    assert_eq!(
        daemon
            .api("POST", &msgs_path, Some(json!({ "text": "true" })))
            .0,
        200
    );
    let settled = daemon.wait_settled(&tab_id, 2);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    let m1 = &settled["messages"].as_array().unwrap()[1];
    assert_eq!(m1["exitCode"].as_i64(), Some(0));
    assert_eq!(m1["status"].as_str(), Some("complete"));
    assert!(m1["error"].is_null(), "expected null error: {m1}");
    assert_eq!(m1["text"].as_str(), Some(""));
    assert!(m1["segments"].as_array().unwrap().is_empty());

    // 2) Silent non-zero command (`false`): exitCode 1, status error, error "Exited with code 1", empty text, tab stays idle.
    assert_eq!(
        daemon
            .api("POST", &msgs_path, Some(json!({ "text": "false" })))
            .0,
        200
    );
    let settled = daemon.wait_settled(&tab_id, 4);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    let m2 = &settled["messages"].as_array().unwrap()[3];
    assert_eq!(m2["exitCode"].as_i64(), Some(1));
    assert_eq!(m2["status"].as_str(), Some("error"));
    assert_eq!(m2["error"].as_str(), Some("Exited with code 1"));
    assert_eq!(m2["text"].as_str(), Some(""));
    assert!(m2["segments"].as_array().unwrap().is_empty());

    // 3) Failing command with stderr output still records exitCode, status error, and output.
    assert_eq!(
        daemon
            .api(
                "POST",
                &msgs_path,
                Some(json!({ "text": "echo boom >&2; (exit 3)" }))
            )
            .0,
        200
    );
    let settled = daemon.wait_settled(&tab_id, 6);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    let m3 = &settled["messages"].as_array().unwrap()[5];
    assert_eq!(m3["exitCode"].as_i64(), Some(3));
    assert_eq!(m3["status"].as_str(), Some("error"));
    assert_eq!(m3["error"].as_str(), Some("Exited with code 3"));
    assert!(m3["text"].as_str().unwrap_or("").contains("boom"));

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn issue_51_persistent_bash_session_stdin_and_cleanup() {
    let home = make_temp_dir("agentsterm-rs-51");
    let project = home.join("project");
    fs::create_dir_all(&project).unwrap();
    let daemon = TestDaemon::start(&home, None);

    let tab_id = daemon.create_tab("shell", &home);
    let msgs_path = format!("/api/tabs/{tab_id}/messages");
    let stdin_path = format!("/api/tabs/{tab_id}/stdin");

    // Stdin API error handling when idle / bad request / missing tab.
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs/tab_missing/stdin",
        Some(json!({ "data": "x\n" })),
    );
    assert_eq!(st, 404, "{err}");
    let (st, err) = daemon.api("POST", &stdin_path, Some(json!({})));
    assert_eq!(st, 400, "{err}");
    let (st, err) = daemon.api("POST", &stdin_path, Some(json!({ "data": "x\n" })));
    assert_eq!(st, 409, "{err}");
    assert!(
        err["error"].as_str().is_some_and(|s| !s.is_empty()),
        "expected non-empty conflict error: {err}"
    );

    // 1) cd + export + local variable + shell function persist across turns.
    assert_eq!(
        daemon
            .api(
                "POST",
                &msgs_path,
                Some(json!({ "text": "cd project && export SHELL_AUDIT_COLOR=blue && LOCAL_VAL=99 && myfn() { echo \"fn:$1\"; }" }))
            )
            .0,
        200
    );
    let settled = daemon.wait_settled(&tab_id, 2);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    assert_eq!(
        settled["tab"]["cwd"].as_str(),
        Some(project.to_string_lossy().as_ref())
    );
    let m1 = &settled["messages"].as_array().unwrap()[1];
    assert_eq!(m1["exitCode"].as_i64(), Some(0));
    assert_eq!(m1["text"].as_str(), Some(""));

    assert_eq!(
        daemon
            .api(
                "POST",
                &msgs_path,
                Some(json!({ "text": "pwd && printenv SHELL_AUDIT_COLOR && echo \"local=$LOCAL_VAL\" && myfn ok" }))
            )
            .0,
        200
    );
    let settled = daemon.wait_settled(&tab_id, 4);
    let m2 = &settled["messages"].as_array().unwrap()[3];
    let m2_text = m2["text"].as_str().unwrap_or("");
    assert_eq!(m2["exitCode"].as_i64(), Some(0));
    assert!(
        m2_text.contains(project.to_string_lossy().as_ref()),
        "{m2_text}"
    );
    assert!(m2_text.contains("blue"), "{m2_text}");
    assert!(m2_text.contains("local=99"), "{m2_text}");
    assert!(m2_text.contains("fn:ok"), "{m2_text}");

    // 2) Interactive stdin: read -r answer blocks until POST /stdin sends "hello\n".
    assert_eq!(
        daemon
            .api(
                "POST",
                &msgs_path,
                Some(json!({ "text": "read -r answer && echo \"got:$answer\"" }))
            )
            .0,
        200
    );
    thread::sleep(Duration::from_millis(150));
    let (_, mid) = daemon.api("GET", &msgs_path, None);
    assert_eq!(
        mid["tab"]["status"].as_str(),
        Some("working"),
        "read -r should stay blocked waiting for stdin"
    );
    let (st, stdin_res) = daemon.api("POST", &stdin_path, Some(json!({ "data": "hello\n" })));
    assert_eq!(st, 200, "{stdin_res}");
    assert_eq!(stdin_res["ok"].as_bool(), Some(true));
    let settled = daemon.wait_settled(&tab_id, 6);
    let m3 = &settled["messages"].as_array().unwrap()[5];
    assert_eq!(m3["exitCode"].as_i64(), Some(0));
    assert!(
        m3["text"].as_str().unwrap_or("").contains("got:hello"),
        "{m3}"
    );

    // 3) Interactive stdin EOF unblocks read.
    assert_eq!(
        daemon
            .api(
                "POST",
                &msgs_path,
                Some(json!({ "text": "read -r answer || echo stdin-closed" }))
            )
            .0,
        200
    );
    thread::sleep(Duration::from_millis(150));
    let (st, eof_res) = daemon.api("POST", &stdin_path, Some(json!({ "eof": true })));
    assert_eq!(st, 200, "{eof_res}");
    assert_eq!(eof_res["ok"].as_bool(), Some(true));
    let settled = daemon.wait_settled(&tab_id, 8);
    let m4 = &settled["messages"].as_array().unwrap()[7];
    assert_eq!(m4["exitCode"].as_i64(), Some(0));
    assert!(
        m4["text"].as_str().unwrap_or("").contains("stdin-closed"),
        "{m4}"
    );

    // 4) `exit 7` reports exact exit code 7 and automatically spawns a fresh bash on next turn.
    assert_eq!(
        daemon
            .api("POST", &msgs_path, Some(json!({ "text": "exit 7" })))
            .0,
        200
    );
    let settled = daemon.wait_settled(&tab_id, 10);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    let m5 = &settled["messages"].as_array().unwrap()[9];
    assert_eq!(m5["exitCode"].as_i64(), Some(7));
    assert_eq!(m5["status"].as_str(), Some("error"));
    assert_eq!(m5["error"].as_str(), Some("Exited with code 7"));

    assert_eq!(
        daemon
            .api(
                "POST",
                &msgs_path,
                Some(json!({ "text": "pwd && echo respawned" }))
            )
            .0,
        200
    );
    let settled = daemon.wait_settled(&tab_id, 12);
    let m6 = &settled["messages"].as_array().unwrap()[11];
    assert_eq!(m6["exitCode"].as_i64(), Some(0));
    assert!(
        m6["text"].as_str().unwrap_or("").contains("respawned"),
        "{m6}"
    );
    assert!(
        m6["text"]
            .as_str()
            .unwrap_or("")
            .contains(project.to_string_lossy().as_ref()),
        "respawned shell should start in tab.cwd: {m6}"
    );

    // 5) Closing the tab cleans up the session temp directory.
    let tmp_root = home.join(".agents-term/tmp");
    let has_shell_dir = || {
        fs::read_dir(&tmp_root)
            .ok()
            .map(|it| {
                it.flatten().any(|e| {
                    e.file_name()
                        .to_string_lossy()
                        .starts_with(&format!("shell-{tab_id}-"))
                })
            })
            .unwrap_or(false)
    };
    assert!(has_shell_dir(), "expected active persistent shell temp dir");
    assert_eq!(
        daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None).0,
        200
    );
    assert!(
        !has_shell_dir(),
        "closing shell tab must clean up persistent shell temp dir"
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn issue_53_shell_queue_preserves_submission_boundaries() {
    let home = make_temp_dir("agentsterm-rs-53");
    let work = home.join("work");
    fs::create_dir_all(&work).unwrap();
    let daemon = TestDaemon::start(&home, None);
    let tab_id = daemon.create_tab("shell", &work);
    let msgs_path = format!("/api/tabs/{tab_id}/messages");

    // Start a command that signals readiness then sleeps briefly.
    let (st, _) = daemon.api(
        "POST",
        &msgs_path,
        Some(json!({ "text": "touch started && sleep 0.6 && echo first-done" })),
    );
    assert_eq!(st, 200);

    let started = work.join("started");
    let deadline = Instant::now() + Duration::from_secs(5);
    while !started.exists() && Instant::now() < deadline {
        thread::sleep(Duration::from_millis(25));
    }
    assert!(started.exists(), "first shell command never started");

    // Queue two separate commands while the first is running.
    let (st, q1) = daemon.api("POST", &msgs_path, Some(json!({ "text": "set -e; false" })));
    assert_eq!(st, 200);
    assert_eq!(q1["queued"].as_bool(), Some(true));
    assert_eq!(q1["tab"]["queuedMessages"].as_array().unwrap().len(), 1);

    let (st, q2) = daemon.api(
        "POST",
        &msgs_path,
        Some(json!({ "text": "echo second-ran" })),
    );
    assert_eq!(st, 200);
    assert_eq!(q2["queued"].as_bool(), Some(true));
    assert_eq!(q2["tab"]["queuedMessages"].as_array().unwrap().len(), 2);

    // Wait until all 3 turns (6 messages) finish and queue is completely drained.
    let settled = daemon.wait_settled(&tab_id, 6);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    assert!(settled["tab"]["queuedMessages"]
        .as_array()
        .unwrap()
        .is_empty());

    let msgs = settled["messages"].as_array().unwrap();
    assert_eq!(msgs.len(), 6, "expected 3 separate turns: {msgs:?}");

    // Turn 1
    assert_eq!(msgs[0]["role"].as_str(), Some("user"));
    assert_eq!(msgs[1]["exitCode"].as_i64(), Some(0));
    assert_eq!(msgs[1]["status"].as_str(), Some("complete"));
    assert!(msgs[1]["text"]
        .as_str()
        .unwrap_or("")
        .contains("first-done"));

    // Turn 2: `set -e; false` ran as its own turn, exited 1, and did NOT swallow Turn 3.
    assert_eq!(msgs[2]["role"].as_str(), Some("user"));
    assert_eq!(msgs[2]["text"].as_str(), Some("set -e; false"));
    assert_eq!(msgs[3]["exitCode"].as_i64(), Some(1));
    assert_eq!(msgs[3]["status"].as_str(), Some("error"));
    assert_eq!(msgs[3]["error"].as_str(), Some("Exited with code 1"));
    assert_eq!(msgs[3]["text"].as_str(), Some(""));

    // Turn 3: `echo second-ran` ran cleanly in its own turn after the failing turn.
    assert_eq!(msgs[4]["role"].as_str(), Some("user"));
    assert_eq!(msgs[4]["text"].as_str(), Some("echo second-ran"));
    assert_eq!(msgs[5]["exitCode"].as_i64(), Some(0));
    assert_eq!(msgs[5]["status"].as_str(), Some("complete"));
    assert!(msgs[5]["error"].is_null());
    assert!(msgs[5]["text"]
        .as_str()
        .unwrap_or("")
        .contains("second-ran"));

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

struct TestWsClient {
    stream: TcpStream,
}

enum TestWsFrame {
    Text(String),
    Binary(Vec<u8>),
    Close,
}

impl TestWsClient {
    fn connect(port: u16, path_and_query: &str, token: Option<&str>) -> Result<Self, u16> {
        Self::connect_with_headers(port, path_and_query, token, &[])
    }

    fn connect_with_headers(
        port: u16,
        path_and_query: &str,
        token: Option<&str>,
        extra_headers: &[(&str, &str)],
    ) -> Result<Self, u16> {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).expect("connect ws");
        stream
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        let mut req = format!(
            "GET {path_and_query} HTTP/1.1\r\n\
             Host: 127.0.0.1:{port}\r\n\
             Upgrade: websocket\r\n\
             Connection: Upgrade\r\n\
             Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\
             Sec-WebSocket-Version: 13\r\n"
        );
        if let Some(tok) = token {
            req.push_str(&format!("Authorization: Bearer {tok}\r\n"));
        }
        for (name, value) in extra_headers {
            req.push_str(&format!("{name}: {value}\r\n"));
        }
        req.push_str("\r\n");
        stream.write_all(req.as_bytes()).unwrap();
        stream.flush().unwrap();

        let mut header_buf = Vec::new();
        let mut b = [0u8; 1];
        while !header_buf.ends_with(b"\r\n\r\n") {
            stream.read_exact(&mut b).unwrap();
            header_buf.push(b[0]);
        }
        let header_str = String::from_utf8_lossy(&header_buf);
        let status: u16 = header_str
            .lines()
            .next()
            .unwrap_or("")
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        if status != 101 {
            return Err(status);
        }
        Ok(Self { stream })
    }

    fn send_frame(&mut self, opcode: u8, payload: &[u8]) {
        let mask = [0x12u8, 0x34, 0x56, 0x78];
        let mut out = Vec::with_capacity(14 + payload.len());
        out.push(0x80 | opcode);
        let len = payload.len();
        if len < 126 {
            out.push(0x80 | (len as u8));
        } else if len <= 65535 {
            out.push(0x80 | 126);
            out.extend_from_slice(&(len as u16).to_be_bytes());
        } else {
            out.push(0x80 | 127);
            out.extend_from_slice(&(len as u64).to_be_bytes());
        }
        out.extend_from_slice(&mask);
        for (i, byte) in payload.iter().enumerate() {
            out.push(byte ^ mask[i % 4]);
        }
        self.stream.write_all(&out).unwrap();
        self.stream.flush().unwrap();
    }

    fn send_text(&mut self, text: &str) {
        self.send_frame(0x1, text.as_bytes());
    }

    fn send_binary(&mut self, data: &[u8]) {
        self.send_frame(0x2, data);
    }

    fn read_frame(&mut self) -> Option<TestWsFrame> {
        loop {
            let mut hdr = [0u8; 2];
            if self.stream.read_exact(&mut hdr).is_err() {
                return None;
            }
            let opcode = hdr[0] & 0x0F;
            let masked = (hdr[1] & 0x80) != 0;
            let mut len = (hdr[1] & 0x7F) as u64;
            if len == 126 {
                let mut ext = [0u8; 2];
                self.stream.read_exact(&mut ext).ok()?;
                len = u16::from_be_bytes(ext) as u64;
            } else if len == 127 {
                let mut ext = [0u8; 8];
                self.stream.read_exact(&mut ext).ok()?;
                len = u64::from_be_bytes(ext);
            }
            let mask_key = if masked {
                let mut m = [0u8; 4];
                self.stream.read_exact(&mut m).ok()?;
                Some(m)
            } else {
                None
            };
            let mut payload = vec![0u8; len as usize];
            if len > 0 {
                self.stream.read_exact(&mut payload).ok()?;
            }
            if let Some(m) = mask_key {
                for (i, byte) in payload.iter_mut().enumerate() {
                    *byte ^= m[i % 4];
                }
            }
            match opcode {
                0x1 => {
                    return Some(TestWsFrame::Text(
                        String::from_utf8_lossy(&payload).into_owned(),
                    ))
                }
                0x2 => return Some(TestWsFrame::Binary(payload)),
                0x8 => return Some(TestWsFrame::Close),
                0x9 => self.send_frame(0xA, &payload),
                _ => continue,
            }
        }
    }
}

fn read_pty_until_contains(
    ws: &mut TestWsClient,
    last_seq: &mut u64,
    needle: &str,
    timeout: Duration,
) -> String {
    let deadline = Instant::now() + timeout;
    let mut text = String::new();
    while Instant::now() < deadline {
        ws.stream
            .set_read_timeout(Some(Duration::from_millis(250)))
            .unwrap();
        if let Some(TestWsFrame::Binary(frame)) = ws.read_frame() {
            assert!(frame.len() >= 8);
            let seq = u64::from_be_bytes(frame[..8].try_into().unwrap());
            let chunk = &frame[8..];
            *last_seq = (*last_seq).max(seq + chunk.len() as u64);
            text.push_str(&String::from_utf8_lossy(chunk));
            if text.contains(needle) {
                return text;
            }
        }
    }
    panic!("Timed out waiting for PTY output containing {needle:?}; got: {text:?}");
}

#[test]
fn pty_shell_tab_autocomplete_ctrl_c_no_echo_resize_reconnect_and_restart() {
    let home = make_temp_dir("herdr-pty-home");
    let work = home.join("work");
    fs::create_dir_all(&work).unwrap();
    fs::write(work.join("my spaced file.txt"), "hello").unwrap();

    let daemon = TestDaemon::start(&home, None);

    // 1. /api/info advertises PTY capability.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(info["pty"]["version"].as_u64(), Some(1));
    assert!(info["pty"]["bufferBytes"].as_u64().unwrap_or(0) >= 1024 * 1024);

    // 2. Default shell tab retains Command mode; invalid shellMode is rejected.
    let (st, cmd_tab) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "cwd": work.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    assert_eq!(cmd_tab["tab"]["shellMode"].as_str(), Some("command"));
    let cmd_tab_id = cmd_tab["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "shellMode": "bogus", "cwd": work.to_string_lossy() })),
    );
    assert_eq!(st, 400);

    // 3. Opt-in PTY shell tab persists shellMode="pty" and rejects Command message/stdin APIs.
    let (st, pty_tab) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "shell",
            "shellMode": "pty",
            "cwd": work.to_string_lossy(),
            "title": "PTY Test"
        })),
    );
    assert_eq!(st, 200);
    assert_eq!(pty_tab["tab"]["shellMode"].as_str(), Some("pty"));
    let pty_tab_id = pty_tab["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{pty_tab_id}/messages"),
        Some(json!({ "text": "echo nope" })),
    );
    assert_eq!(st, 400);
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{pty_tab_id}/stdin"),
        Some(json!({ "data": "nope\n" })),
    );
    assert_eq!(st, 400);
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{pty_tab_id}/interrupt"),
        Some(json!({ "text": "echo bypassed", "processQueue": true })),
    );
    assert_eq!(st, 400);
    let (_, msgs_resp) = daemon.api("GET", &format!("/api/tabs/{pty_tab_id}/messages"), None);
    assert!(
        msgs_resp["messages"].as_array().unwrap().is_empty(),
        "PTY tab must never persist messages from rejected interrupt: {msgs_resp}"
    );

    // 4. PTY WS enforces auth and rejects Command-mode tabs.
    assert_eq!(
        TestWsClient::connect(daemon.port, &format!("/api/tabs/{pty_tab_id}/pty"), None).err(),
        Some(401)
    );
    assert_eq!(
        TestWsClient::connect(
            daemon.port,
            &format!("/api/tabs/{cmd_tab_id}/pty"),
            Some(&daemon.token),
        )
        .err(),
        Some(400)
    );

    // 5. Connect to PTY WS, read ready + replay_end.
    let mut ws = TestWsClient::connect(
        daemon.port,
        &format!("/api/tabs/{pty_tab_id}/pty?afterSeq=0&cols=80&rows=24"),
        Some(&daemon.token),
    )
    .expect("connect pty ws");

    let ready_val: Value = match ws.read_frame().unwrap() {
        TestWsFrame::Text(s) => serde_json::from_str(&s).unwrap(),
        _ => panic!("expected ready text frame"),
    };
    assert_eq!(ready_val["type"].as_str(), Some("ready"));
    assert_eq!(ready_val["running"].as_bool(), Some(true));
    assert_eq!(ready_val["cols"].as_u64(), Some(80));
    assert_eq!(ready_val["rows"].as_u64(), Some(24));
    let session_id = ready_val["sessionId"].as_str().unwrap().to_string();

    let mut last_seq = ready_val["replayFrom"].as_u64().unwrap_or(0);
    loop {
        match ws.read_frame().unwrap() {
            TestWsFrame::Binary(frame) => {
                let seq = u64::from_be_bytes(frame[..8].try_into().unwrap());
                last_seq = last_seq.max(seq + (frame.len() - 8) as u64);
            }
            TestWsFrame::Text(s) => {
                let v: Value = serde_json::from_str(&s).unwrap();
                if v["type"].as_str() == Some("replay_end") {
                    break;
                }
            }
            TestWsFrame::Close => panic!("unexpected close before replay_end"),
        }
    }

    // 6. Tab-complete a filename containing spaces!
    ws.send_binary(b"ls my\t");
    let completed =
        read_pty_until_contains(&mut ws, &mut last_seq, "spaced", Duration::from_secs(5));
    assert!(completed.contains("file.txt") || completed.contains("spaced"));
    ws.send_binary(b"\n");
    let _ = read_pty_until_contains(
        &mut ws,
        &mut last_seq,
        "my spaced file.txt",
        Duration::from_secs(5),
    );

    // 7. Ctrl+C interrupts a running foreground sleep.
    ws.send_binary(b"sleep 30\n");
    thread::sleep(Duration::from_millis(200));
    ws.send_binary(&[0x03]);
    ws.send_binary(b"echo AFTER_SIGINT\n");
    let _ = read_pty_until_contains(
        &mut ws,
        &mut last_seq,
        "AFTER_SIGINT",
        Duration::from_secs(5),
    );

    // 8. No-echo secret input is NOT echoed back in PTY output.
    ws.send_binary(b"stty -echo; read -r s; stty echo; printf 'LEN=%d\\n' \"${#s}\"\n");
    thread::sleep(Duration::from_millis(200));
    ws.send_binary(b"disposable-secret-141\n");
    let no_echo_out =
        read_pty_until_contains(&mut ws, &mut last_seq, "LEN=21", Duration::from_secs(5));
    assert!(
        !no_echo_out.contains("disposable-secret-141"),
        "No-echo secret must not appear in PTY output: {no_echo_out:?}"
    );

    // 9. Resize updates PTY dimensions.
    ws.send_text(&json!({ "type": "resize", "cols": 110, "rows": 35 }).to_string());
    thread::sleep(Duration::from_millis(100));
    ws.send_binary(b"stty size\n");
    let _ = read_pty_until_contains(&mut ws, &mut last_seq, "35 110", Duration::from_secs(5));

    // 10. Disconnect and warm reconnect from last_seq with sessionId (no truncation!).
    drop(ws);
    let mut ws2 = TestWsClient::connect(
        daemon.port,
        &format!(
            "/api/tabs/{pty_tab_id}/pty?afterSeq={last_seq}&sessionId={session_id}&cols=110&rows=35"
        ),
        Some(&daemon.token),
    )
    .expect("warm reconnect pty ws");
    let ready2: Value = match ws2.read_frame().unwrap() {
        TestWsFrame::Text(s) => serde_json::from_str(&s).unwrap(),
        _ => panic!("expected ready2"),
    };
    assert_eq!(ready2["sessionId"].as_str(), Some(session_id.as_str()));
    assert_eq!(ready2["truncated"].as_bool(), Some(false));
    assert_eq!(ready2["replayFrom"].as_u64(), Some(last_seq));

    loop {
        if let TestWsFrame::Text(s) = ws2.read_frame().unwrap() {
            let v: Value = serde_json::from_str(&s).unwrap();
            if v["type"].as_str() == Some("replay_end") {
                break;
            }
        }
    }
    ws2.send_binary(b"exit 0\n");
    let exit_deadline = Instant::now() + Duration::from_secs(5);
    let mut saw_exit = false;
    while Instant::now() < exit_deadline {
        if let Some(TestWsFrame::Text(s)) = ws2.read_frame() {
            let v: Value = serde_json::from_str(&s).unwrap();
            if v["type"].as_str() == Some("exit") {
                assert_eq!(v["exitCode"].as_i64(), Some(0));
                saw_exit = true;
                break;
            }
        }
    }
    assert!(saw_exit, "expected exit frame after `exit 0`");

    ws2.send_text(&json!({ "type": "restart", "cols": 80, "rows": 24 }).to_string());
    let ready3: Value = match ws2.read_frame().unwrap() {
        TestWsFrame::Text(s) => serde_json::from_str(&s).unwrap(),
        _ => panic!("expected ready3 after restart"),
    };
    assert_eq!(ready3["type"].as_str(), Some("ready"));
    assert_eq!(ready3["running"].as_bool(), Some(true));
    assert_ne!(ready3["sessionId"].as_str(), Some(session_id.as_str()));

    drop(ws2);
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{pty_tab_id}"), None);
    assert_eq!(st, 200);

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn pty_ws_query_restart_trailing_output_and_delete_kills_jobs() {
    let home = make_temp_dir("herdr-pty-audit-fixes");
    let work = home.join("work");
    fs::create_dir_all(&work).unwrap();
    let daemon = TestDaemon::start(&home, None);

    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "shell",
            "shellMode": "pty",
            "cwd": work.to_string_lossy(),
            "title": "PTY Lifecycle"
        })),
    );
    assert_eq!(st, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    // 1. Connect, emit trailing output right before exit 0, and verify output arrives BEFORE exit.
    let mut ws = TestWsClient::connect(
        daemon.port,
        &format!("/api/tabs/{tab_id}/pty?afterSeq=0&cols=80&rows=24"),
        Some(&daemon.token),
    )
    .expect("connect pty ws");
    let ready1: Value = match ws.read_frame().unwrap() {
        TestWsFrame::Text(s) => serde_json::from_str(&s).unwrap(),
        _ => panic!("expected ready1"),
    };
    let sess1 = ready1["sessionId"].as_str().unwrap().to_string();
    loop {
        if let TestWsFrame::Text(s) = ws.read_frame().unwrap() {
            let v: Value = serde_json::from_str(&s).unwrap();
            if v["type"].as_str() == Some("replay_end") {
                break;
            }
        }
    }

    ws.send_binary(b"echo BYE_BEFORE_EXIT_141; exit 0\n");
    let mut output_before_exit = String::new();
    let mut saw_exit = false;
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        match ws.read_frame() {
            Some(TestWsFrame::Binary(frame)) => {
                output_before_exit.push_str(&String::from_utf8_lossy(&frame[8..]));
            }
            Some(TestWsFrame::Text(s)) => {
                let v: Value = serde_json::from_str(&s).unwrap();
                if v["type"].as_str() == Some("exit") {
                    assert_eq!(v["exitCode"].as_i64(), Some(0));
                    saw_exit = true;
                    break;
                }
            }
            _ => break,
        }
    }
    assert!(saw_exit, "expected exit frame");
    assert!(
        output_before_exit.contains("BYE_BEFORE_EXIT_141"),
        "expected trailing output before exit frame, got: {output_before_exit:?}"
    );
    drop(ws);

    // 2. Reconnect to the exited session with `?restart=1`: must spawn a fresh running session.
    let mut ws2 = TestWsClient::connect(
        daemon.port,
        &format!("/api/tabs/{tab_id}/pty?restart=1&cols=90&rows=30"),
        Some(&daemon.token),
    )
    .expect("connect pty ws with restart=1");
    let ready2: Value = match ws2.read_frame().unwrap() {
        TestWsFrame::Text(s) => serde_json::from_str(&s).unwrap(),
        _ => panic!("expected ready2"),
    };
    assert_eq!(ready2["type"].as_str(), Some("ready"));
    assert_eq!(ready2["running"].as_bool(), Some(true));
    assert_eq!(ready2["cols"].as_u64(), Some(90));
    assert_eq!(ready2["rows"].as_u64(), Some(30));
    assert_ne!(ready2["sessionId"].as_str(), Some(sess1.as_str()));

    let mut last_seq = ready2["replayFrom"].as_u64().unwrap_or(0);
    loop {
        match ws2.read_frame().unwrap() {
            TestWsFrame::Binary(frame) => {
                let seq = u64::from_be_bytes(frame[..8].try_into().unwrap());
                last_seq = last_seq.max(seq + (frame.len() - 8) as u64);
            }
            TestWsFrame::Text(s) => {
                let v: Value = serde_json::from_str(&s).unwrap();
                if v["type"].as_str() == Some("replay_end") {
                    break;
                }
            }
            TestWsFrame::Close => panic!("unexpected close before replay_end"),
        }
    }

    // 3. Start a foreground `sleep 60` job and verify deleting the tab terminates it cleanly.
    let pid_file = work.join("sleep.pid");
    let cmd = format!("sleep 60 & echo $! > {}; fg || wait\n", pid_file.display());
    ws2.send_binary(cmd.as_bytes());
    let pid_deadline = Instant::now() + Duration::from_secs(5);
    let mut sleep_pid: Option<i32> = None;
    while Instant::now() < pid_deadline {
        if let Ok(raw) = fs::read_to_string(&pid_file) {
            if let Ok(p) = raw.trim().parse::<i32>() {
                sleep_pid = Some(p);
                break;
            }
        }
        thread::sleep(Duration::from_millis(50));
    }
    let sleep_pid = sleep_pid.expect("sleep.pid never written");
    assert_eq!(
        unsafe { libc::kill(sleep_pid as libc::pid_t, 0) },
        0,
        "sleep process should be alive before DELETE"
    );

    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);

    // Confirm `sleep 60` dies promptly after tab deletion.
    let kill_deadline = Instant::now() + Duration::from_secs(3);
    loop {
        let alive = fs::read_to_string(format!("/proc/{sleep_pid}/stat"))
            .ok()
            .and_then(|raw| {
                raw.rfind(')')
                    .and_then(|i| raw.get(i + 1..))
                    .map(str::to_string)
            })
            .and_then(|rest| rest.split_ascii_whitespace().next().map(str::to_string))
            .is_some_and(|state| state != "Z" && state != "X");
        if !alive {
            break;
        }
        assert!(
            Instant::now() < kill_deadline,
            "sleep job (pid {sleep_pid}) survived DELETE /api/tabs/:id"
        );
        thread::sleep(Duration::from_millis(50));
    }

    // Suppress unused warning on last_seq if compiler checks.
    let _ = last_seq;
    drop(ws2);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn patch_tab_rejects_non_string_title_and_permission_mode() {
    let home = make_temp_dir("patch-tab-validation");
    let work = home.join("work");
    fs::create_dir_all(&work).unwrap();
    let daemon = TestDaemon::start(&home, None);

    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "agy",
            "title": "Original Title",
            "cwd": work.to_string_lossy(),
            "permissionMode": "full-access",
        })),
    );
    assert_eq!(st, 200, "create tab failed: {created}");
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    // Non-string title must fail with 400 and leave tab untouched.
    let (st, err_body) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "title": 12345 })),
    );
    assert_eq!(st, 400, "expected 400 for non-string title: {err_body}");

    // Non-string permissionMode must fail with 400 and leave tab untouched.
    let (st, err_body) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "permissionMode": { "bad": true } })),
    );
    assert_eq!(
        st, 400,
        "expected 400 for non-string permissionMode: {err_body}"
    );

    // Valid trimmed strings still succeed.
    let (st, patched) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "title": "  Renamed Title  ", "permissionMode": "  plan  " })),
    );
    assert_eq!(st, 200, "valid patch failed: {patched}");
    assert_eq!(patched["tab"]["title"], "Renamed Title");
    assert_eq!(patched["tab"]["permissionMode"], "plan");

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

fn read_ws_event_of_type(ws: &mut TestWsClient, wanted: &str) -> Value {
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        if let Some(TestWsFrame::Text(txt)) = ws.read_frame() {
            if let Ok(v) = serde_json::from_str::<Value>(&txt) {
                if v.get("type").and_then(Value::as_str) == Some(wanted) {
                    return v;
                }
            }
        }
    }
    panic!("Timed out waiting for WS event of type '{wanted}'");
}

#[test]
fn artifact_preview_relays_a_large_page_to_the_app_and_saves_its_screenshot() {
    let home = make_temp_dir("agentsterm-rs-artifact-preview");
    let daemon = TestDaemon::start(&home, None);

    // Stand in for the phone app: announce the preview command, then answer one request.
    let mut app = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut app, "snapshot");
    app.send_text(
        r#"{"type":"app_hello","reporter":{"enabled":true,"commands":["ping","artifact_preview"]}}"#,
    );

    // Larger than the default 2 MB request body limit once JSON-escaped and wrapped.
    let filler = "<p>\"quoted\" line</p>\n".repeat(95_000);
    let html = format!("<html><body>{filler}</body></html>");
    assert!(html.len() > 1_900_000 && html.len() < 2 * 1024 * 1024);
    let page = home.join("big.html");
    fs::write(&page, &html).unwrap();
    let shot = home.join("preview.png");

    let cli = Command::new(bin_path())
        .args(["artifact", "preview", "--file"])
        .arg(&page)
        .arg("-o")
        .arg(&shot)
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();

    let request = read_ws_event_of_type(&mut app, "app_state_request");
    assert_eq!(request["command"].as_str(), Some("artifact_preview"));
    assert_eq!(request["args"]["html"].as_str(), Some(html.as_str()));
    let response = json!({
        "type": "app_state_response",
        "requestId": request["requestId"],
        "ok": true,
        "result": {
            "pngBase64": "iVBORw0KGgo=",
            "viewport": { "width": 412, "height": 777, "devicePixelRatio": 2.625, "scrollHeight": 777 },
            "console": [],
        },
    });
    app.send_text(&response.to_string());

    let out = cli.wait_with_output().unwrap();
    assert!(
        out.status.success(),
        "artifact preview failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let printed: Value = serde_json::from_slice(&out.stdout).unwrap();
    assert_eq!(printed["result"]["viewport"]["height"], json!(777));
    assert!(printed["result"].get("pngBase64").is_none());
    assert_eq!(fs::read(&shot).unwrap(), b"\x89PNG\r\n\x1a\n");

    drop(app);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn html_artifacts_rest_security_headers_and_ws_events() {
    let home = make_temp_dir("agentsterm-rs-artifacts-rest");
    let daemon = TestDaemon::start(&home, None);

    // /api/info advertises the artifacts and skills capabilities, and keeps defaultSystemPrompt
    // lean (HTML Artifacts guidance now lives in the per-message Built-in Skill).
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(
        info["artifacts"]["maxBytes"].as_u64(),
        Some(2 * 1024 * 1024)
    );
    assert_eq!(info["artifacts"]["maxPerTab"].as_u64(), Some(50));
    assert_eq!(info["artifacts"]["mimeTypes"], json!(["text/html"]));
    assert!(info["artifacts"]["gistPublishAvailable"].is_boolean());
    assert_eq!(info["skills"]["maxPerMessage"].as_u64(), Some(5));
    assert_eq!(info["skills"]["maxInstructionBytes"].as_u64(), Some(16384));
    assert!(!info["defaultSystemPrompt"]
        .as_str()
        .unwrap_or("")
        .contains("agentsterm-daemon artifact create"));

    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut ws, "snapshot");

    let tab_id = daemon.create_tab("claude", &home);
    let html = "<!DOCTYPE html><html><head><title>Sales &amp; Profit</title></head><body><h1>Hello</h1></body></html>";

    let (st, created) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": html })),
    );
    assert_eq!(st, 200, "create artifact failed: {created}");
    let art = &created["artifact"];
    let art_id = art["id"].as_str().unwrap().to_string();
    assert!(art_id.starts_with("art_"));
    assert_eq!(art["tabId"].as_str(), Some(tab_id.as_str()));
    assert!(art["messageId"].is_null());
    assert_eq!(art["title"].as_str(), Some("Sales & Profit"));
    assert_eq!(art["mimeType"].as_str(), Some("text/html"));
    assert_eq!(art["bytes"].as_u64(), Some(html.len() as u64));
    assert_eq!(art["sha256"].as_str().unwrap().len(), 64);
    assert!(art["gistId"].is_null());
    assert!(art["gistUrl"].is_null());

    // WS broadcasts artifact_created.
    let ws_ev = read_ws_event_of_type(&mut ws, "artifact_created");
    assert_eq!(ws_ev["tabId"].as_str(), Some(tab_id.as_str()));
    assert_eq!(ws_ev["artifact"]["id"].as_str(), Some(art_id.as_str()));

    // Private on-disk layout: 0700 artifacts dir, 0600 .html and .json files.
    let art_dir = home
        .join(".agents-term")
        .join("agents_tabs")
        .join(&tab_id)
        .join("artifacts");
    let html_path = art_dir.join(format!("{art_id}.html"));
    let meta_path = art_dir.join(format!("{art_id}.json"));
    assert_eq!(fs::metadata(&art_dir).unwrap().mode() & 0o777, 0o700);
    assert_eq!(fs::metadata(&html_path).unwrap().mode() & 0o777, 0o600);
    assert_eq!(fs::metadata(&meta_path).unwrap().mode() & 0o777, 0o600);
    assert_eq!(fs::read_to_string(&html_path).unwrap(), html);

    // List, get metadata, and GET /api/tabs/:id/messages top-level artifacts array.
    let (st, listed) = daemon.api("GET", &format!("/api/tabs/{tab_id}/artifacts"), None);
    assert_eq!(st, 200);
    assert_eq!(listed["artifacts"].as_array().unwrap().len(), 1);
    assert_eq!(listed["artifacts"][0]["id"].as_str(), Some(art_id.as_str()));

    let (st, fetched) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}"),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(
        fetched["artifact"]["title"].as_str(),
        Some("Sales & Profit")
    );

    let (st, msgs_resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    assert_eq!(msgs_resp["artifacts"].as_array().unwrap().len(), 1);
    assert_eq!(
        msgs_resp["artifacts"][0]["id"].as_str(),
        Some(art_id.as_str())
    );

    // Content download carries strict security headers and exact bytes.
    let content_path = format!("/api/tabs/{tab_id}/artifacts/{art_id}/content");
    let (st, head, body) = daemon.api_raw("GET", &content_path, Some(&daemon.token), None);
    assert_eq!(st, 200);
    let head_lower = head.to_ascii_lowercase();
    assert!(
        head_lower.contains("content-type: text/html; charset=utf-8"),
        "{head}"
    );
    assert!(
        head_lower.contains("x-content-type-options: nosniff"),
        "{head}"
    );
    assert!(
        head_lower.contains("content-security-policy: sandbox; default-src 'none'"),
        "{head}"
    );
    assert!(
        head_lower.contains("content-disposition: attachment; filename=\"sales-profit.html\""),
        "{head}"
    );
    assert!(
        head_lower.contains("cache-control: private, no-cache"),
        "{head}"
    );
    assert_eq!(body, html.as_bytes());

    // Auth & validation rejections.
    let (st, _, _) = daemon.api_raw("GET", &content_path, None, None);
    assert_eq!(st, 401);
    for bad in ["art_00", "art_..%2F..%2Fconfig", "config.json"] {
        let (st, _, _) = daemon.api_raw(
            "GET",
            &format!("/api/tabs/{tab_id}/artifacts/{bad}/content"),
            Some(&daemon.token),
            None,
        );
        assert_eq!(st, 404, "{bad}");
    }
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": "   " })),
    );
    assert_eq!(st, 400);
    let huge = "x".repeat(2 * 1024 * 1024 + 1);
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": huge })),
    );
    assert_eq!(st, 413);
    let (st, _) = daemon.api(
        "POST",
        "/api/tabs/tab_missing/artifacts",
        Some(json!({ "html": "<h1>x</h1>" })),
    );
    assert_eq!(st, 404);

    // Closing and reviving the tab retains artifacts.
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    let (st, revived) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200, "revive failed: {revived}");
    assert_eq!(revived["artifacts"].as_array().unwrap().len(), 1);
    assert_eq!(
        revived["artifacts"][0]["id"].as_str(),
        Some(art_id.as_str())
    );

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn agent_turn_creates_html_artifact_via_cli_and_survives_streaming_and_restart() {
    let home = make_temp_dir("agentsterm-rs-artifacts-turn");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let html_file = home.join("demo.html");
    let daemon_bin = bin_path();

    // Fake claude writes an HTML file, registers it via `agentsterm-daemon artifact create`
    // relying solely on daemon-injected $AGENTSTERM_TAB_ID and $AGENTSTERM_MESSAGE_ID,
    // and then continues streaming a text delta.
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
cat <<'EOF' > "{html}"
<!DOCTYPE html><html><head><title>Ignored Tag</title></head><body><main>Dashboard</main></body></html>
EOF
"{daemon}" artifact create --title "Live Dashboard" --file "{html}" > /dev/null
printf '{{"type":"stream_event","session_id":"sess-art","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Built your dashboard."}}}}}}\n'
printf '{{"type":"result","session_id":"sess-art"}}\n'
"#,
            html = html_file.display(),
            daemon = daemon_bin.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let (st, sent) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Build me a dashboard" })),
    );
    assert_eq!(st, 200, "send message failed: {sent}");
    let assistant_msg_id = sent["assistantMessage"]["id"].as_str().unwrap().to_string();

    // Wait for turn to finish.
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut final_msgs = Value::Null;
    while Instant::now() < deadline {
        let (st, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        assert_eq!(st, 200);
        let tab_status = resp["tab"]["status"].as_str().unwrap_or("");
        if tab_status == "idle" || tab_status == "done" {
            final_msgs = resp;
            break;
        }
        thread::sleep(Duration::from_millis(50));
    }
    assert!(
        !final_msgs.is_null(),
        "Timed out waiting for agent turn to complete"
    );

    let assistant_msg = final_msgs["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["id"].as_str() == Some(assistant_msg_id.as_str()))
        .expect("assistant message present");
    assert_eq!(
        assistant_msg["text"].as_str(),
        Some("Built your dashboard.")
    );
    let msg_artifacts = assistant_msg["artifacts"]
        .as_array()
        .expect("assistant message should keep artifacts after subsequent deltas");
    assert_eq!(msg_artifacts.len(), 1);
    let art_id = msg_artifacts[0]["id"].as_str().unwrap().to_string();
    assert_eq!(msg_artifacts[0]["title"].as_str(), Some("Live Dashboard"));
    assert_eq!(
        msg_artifacts[0]["messageId"].as_str(),
        Some(assistant_msg_id.as_str())
    );
    assert_eq!(final_msgs["artifacts"].as_array().unwrap().len(), 1);

    // Exercise `artifact list` and `artifact get` CLI subcommands.
    let list_out = Command::new(&daemon_bin)
        .args(["artifact", "list", "--tab", &tab_id])
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap();
    assert!(
        list_out.status.success(),
        "artifact list failed: {}",
        String::from_utf8_lossy(&list_out.stderr)
    );
    let list_json: Value = serde_json::from_slice(&list_out.stdout).unwrap();
    assert_eq!(list_json["ok"], true);
    assert_eq!(
        list_json["artifacts"][0]["id"].as_str(),
        Some(art_id.as_str())
    );

    let get_out = Command::new(&daemon_bin)
        .args(["artifact", "get", &art_id, "--tab", &tab_id])
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap();
    assert!(get_out.status.success());
    let get_json: Value = serde_json::from_slice(&get_out.stdout).unwrap();
    assert_eq!(
        get_json["artifact"]["title"].as_str(),
        Some("Live Dashboard")
    );

    // Restart daemon and confirm both message.artifacts[] and content survive restart.
    drop(daemon);
    let daemon2 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, after_restart) = daemon2.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    let restarted_msg = after_restart["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["id"].as_str() == Some(assistant_msg_id.as_str()))
        .unwrap();
    assert_eq!(
        restarted_msg["artifacts"][0]["id"].as_str(),
        Some(art_id.as_str())
    );
    let (st, _, content) = daemon2.api_raw(
        "GET",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/content"),
        Some(&daemon2.token),
        None,
    );
    assert_eq!(st, 200);
    assert!(String::from_utf8_lossy(&content).contains("<main>Dashboard</main>"));

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

/// Waits until the tab's agent turn has finished and returns the tab's messages response.
fn wait_for_artifact_turn(daemon: &TestDaemon, tab_id: &str) -> Value {
    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline {
        let (st, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        assert_eq!(st, 200);
        let tab_status = resp["tab"]["status"].as_str().unwrap_or("");
        if tab_status == "idle" || tab_status == "done" {
            return resp;
        }
        thread::sleep(Duration::from_millis(50));
    }
    panic!("Timed out waiting for agent turn to complete");
}

#[test]
fn agent_turn_updates_html_artifact_in_place_via_cli() {
    let home = make_temp_dir("agentsterm-rs-artifacts-update");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let html_file = home.join("deck.html");
    let id_file = home.join("artifact-id.txt");
    let daemon_bin = bin_path();

    // The first turn creates the artifact and remembers its ID. The second turn replaces its
    // HTML with `artifact update`, relying on the injected tab and message IDs.
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
if [ -f "{id_file}" ]; then
  printf '<html><body><main>Version two</main></body></html>' > "{html}"
  "{daemon}" artifact update "$(cat "{id_file}")" --file "{html}" > /dev/null
else
  printf '<html><body><main>Version one</main></body></html>' > "{html}"
  "{daemon}" artifact create --title "Deck" --file "{html}" \
    | sed -n 's/.*"id":"\(art_[0-9a-f]*\)".*/\1/p' > "{id_file}"
fi
printf '{{"type":"stream_event","session_id":"sess-upd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Done."}}}}}}\n'
printf '{{"type":"result","session_id":"sess-upd"}}\n'
"#,
            html = html_file.display(),
            id_file = id_file.display(),
            daemon = daemon_bin.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let messages_path = format!("/api/tabs/{tab_id}/messages");

    let (st, sent) = daemon.api("POST", &messages_path, Some(json!({ "text": "Build it" })));
    assert_eq!(st, 200, "send message failed: {sent}");
    let first_msg_id = sent["assistantMessage"]["id"].as_str().unwrap().to_string();
    let after_create = wait_for_artifact_turn(&daemon, &tab_id);
    let created = after_create["artifacts"][0].clone();
    let art_id = created["id"].as_str().unwrap().to_string();
    assert!(created.get("updatedAt").is_none(), "{created}");

    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut ws, "snapshot");

    let (st, sent) = daemon.api("POST", &messages_path, Some(json!({ "text": "Fix it" })));
    assert_eq!(st, 200, "send message failed: {sent}");
    let second_msg_id = sent["assistantMessage"]["id"].as_str().unwrap().to_string();
    let ws_ev = read_ws_event_of_type(&mut ws, "artifact_updated");
    assert_eq!(ws_ev["artifact"]["id"].as_str(), Some(art_id.as_str()));
    let after_update = wait_for_artifact_turn(&daemon, &tab_id);

    // Still one artifact with the same ID, title and owning message, but new content.
    let artifacts = after_update["artifacts"].as_array().unwrap();
    assert_eq!(artifacts.len(), 1, "{artifacts:?}");
    let updated = &artifacts[0];
    assert_eq!(updated["id"].as_str(), Some(art_id.as_str()));
    assert_eq!(updated["title"].as_str(), Some("Deck"));
    assert_eq!(updated["messageId"].as_str(), Some(first_msg_id.as_str()));
    assert_eq!(updated["createdAt"], created["createdAt"]);
    assert_ne!(updated["sha256"], created["sha256"]);
    assert!(updated["updatedAt"].as_i64().is_some(), "{updated}");

    // Both the original reply and the reply that fixed it show the new version.
    for msg_id in [&first_msg_id, &second_msg_id] {
        let msg = after_update["messages"]
            .as_array()
            .unwrap()
            .iter()
            .find(|m| m["id"].as_str() == Some(msg_id.as_str()))
            .expect("assistant message present");
        let shown = msg["artifacts"].as_array().expect("message artifacts");
        assert_eq!(shown.len(), 1, "{msg}");
        assert_eq!(shown[0]["id"].as_str(), Some(art_id.as_str()));
        assert_eq!(shown[0]["sha256"], updated["sha256"]);
    }

    let content_path = format!("/api/tabs/{tab_id}/artifacts/{art_id}/content");
    let (st, _, content) = daemon.api_raw("GET", &content_path, Some(&daemon.token), None);
    assert_eq!(st, 200);
    assert_eq!(
        String::from_utf8_lossy(&content),
        "<html><body><main>Version two</main></body></html>"
    );

    // Validation: unknown artifact, empty HTML, missing auth.
    let artifact_path = format!("/api/tabs/{tab_id}/artifacts/{art_id}");
    let (st, _) = daemon.api(
        "PUT",
        &format!("/api/tabs/{tab_id}/artifacts/art_0000000000000000"),
        Some(json!({ "html": "<h1>x</h1>" })),
    );
    assert_eq!(st, 404);
    let (st, _) = daemon.api("PUT", &artifact_path, Some(json!({ "html": "  " })));
    assert_eq!(st, 400);
    let (st, _, _) = daemon.api_raw(
        "PUT",
        &artifact_path,
        None,
        Some(b"{\"html\":\"<p>x</p>\"}"),
    );
    assert_eq!(st, 401);

    // An explicit title replaces the old one.
    let (st, retitled) = daemon.api(
        "PUT",
        &artifact_path,
        Some(json!({ "html": "<p>three</p>", "title": "Deck v3" })),
    );
    assert_eq!(st, 200, "{retitled}");
    assert_eq!(retitled["artifact"]["title"].as_str(), Some("Deck v3"));

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn html_artifact_publish_gist_handles_auth_secret_gist_idempotency_and_force() {
    let home = make_temp_dir("agentsterm-rs-artifacts-gist");
    // Place mock `gh` in $HOME/.local/bin so enriched_path() resolves it ahead of /usr/bin/gh.
    let local_bin = home.join(".local/bin");
    fs::create_dir_all(&local_bin).unwrap();
    let mode_file = home.join("gh-mode.txt");
    let args_log = home.join("gh-args.log");
    let stdin_dump = home.join("gh-stdin.html");
    let count_file = home.join("gh-count.txt");
    fs::write(&mode_file, "unauth").unwrap();
    fs::write(&count_file, "0").unwrap();

    write_exec(
        &local_bin.join("gh"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
mode=$(cat "{mode}")
if [ "$1" = "auth" ] && [ "$2" = "token" ]; then
  if [ "$mode" = "authed" ]; then
    printf 'fake-test-token\n'
    exit 0
  fi
  exit 1
fi
if [ "$1" = "gist" ] && [ "$2" = "create" ]; then
  if [ "$mode" != "authed" ]; then
    echo "not logged in" >&2
    exit 1
  fi
  printf '%s\n' "$*" >> "{args}"
  cat > "{stdin_out}"
  c=$(cat "{count}")
  c=$((c + 1))
  printf '%s' "$c" > "{count}"
  if [ "$c" -eq 1 ]; then
    printf 'https://gist.github.com/octocat/a1b2c3d4e5f60718293a4b5c6d7e8f90\n'
  else
    printf 'https://gist.github.com/octocat/fedcba9876543210fedcba9876543210\n'
  fi
  exit 0
fi
exit 2
"#,
            mode = mode_file.display(),
            args = args_log.display(),
            stdin_out = stdin_dump.display(),
            count = count_file.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, None);

    // Unauthenticated gh -> /api/info reports false, publish-gist returns 503 gh_not_authenticated.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(info["artifacts"]["gistPublishAvailable"], json!(false));

    let tab_id = daemon.create_tab("claude", &home);
    let html =
        "<!DOCTYPE html><html><head><title>Secret Chart</title></head><body><svg/></body></html>";
    let (st, created) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": html })),
    );
    assert_eq!(st, 200);
    let art_id = created["artifact"]["id"].as_str().unwrap().to_string();

    let (st, err) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({})),
    );
    assert_eq!(st, 503, "{err}");
    assert_eq!(err["code"].as_str(), Some("gh_not_authenticated"));

    // Authenticate mock gh and connect WS to verify artifact_updated.
    fs::write(&mode_file, "authed").unwrap();
    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut ws, "snapshot");

    let (st, pub1) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({})),
    );
    assert_eq!(st, 200, "publish-gist failed: {pub1}");
    assert_eq!(pub1["alreadyPublished"], json!(false));
    assert_eq!(
        pub1["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );
    assert_eq!(
        pub1["gistUrl"].as_str(),
        Some("https://gist.github.com/octocat/a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );
    assert_eq!(
        pub1["artifact"]["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );

    // Verify gh was called for a secret gist (never --public) with exact HTML on stdin.
    let logged_args = fs::read_to_string(&args_log).unwrap();
    assert!(
        !logged_args.contains("--public"),
        "must never pass --public: {logged_args}"
    );
    assert!(logged_args.contains("secret-chart.html"), "{logged_args}");
    assert_eq!(fs::read_to_string(&stdin_dump).unwrap(), html);

    let ws_updated = read_ws_event_of_type(&mut ws, "artifact_updated");
    assert_eq!(
        ws_updated["artifact"]["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );

    // Second publish without force returns alreadyPublished=true without invoking gh again.
    let (st, pub2) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({})),
    );
    assert_eq!(st, 200);
    assert_eq!(pub2["alreadyPublished"], json!(true));
    assert_eq!(
        pub2["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );
    assert_eq!(fs::read_to_string(&count_file).unwrap(), "1");

    // Third publish with force=true re-publishes and updates metadata.
    let (st, pub3) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({ "force": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(pub3["alreadyPublished"], json!(false));
    assert_eq!(
        pub3["gistId"].as_str(),
        Some("fedcba9876543210fedcba9876543210")
    );
    assert_eq!(fs::read_to_string(&count_file).unwrap(), "2");

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

fn wait_for_tab_idle(daemon: &TestDaemon, tab_id: &str, timeout: Duration) -> Value {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        let (st, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        assert_eq!(st, 200);
        let status = resp["tab"]["status"].as_str().unwrap_or("");
        if status == "idle" || status == "done" || status == "error" {
            return resp;
        }
        thread::sleep(Duration::from_millis(40));
    }
    panic!("Timed out waiting for tab {tab_id} to become idle");
}

#[test]
fn skills_validation_and_immediate_next_message_only_prompt_injection() {
    let home = make_temp_dir("agentsterm-rs-skills-immediate");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let count_file = home.join("turn-count.txt");
    fs::write(&count_file, "0").unwrap();

    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
prompt=""
while [ "$#" -gt 0 ]; do
  if [ "$1" = "--" ]; then
    shift
    if [ "$#" -gt 0 ]; then
      prompt="$1"
    fi
    break
  fi
  shift
done
c=$(cat "{count}")
c=$((c + 1))
printf '%s' "$c" > "{count}"
printf '%s' "$prompt" > "{home}/prompt-$c.txt"
printf '{{"type":"stream_event","session_id":"sess-skill","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Reply %s"}}}}}}\n' "$c"
printf '{{"type":"result","session_id":"sess-skill"}}\n'
"#,
            count = count_file.display(),
            home = home.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));

    // /api/info and WS snapshot advertise skills limits.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(
        info["skills"],
        json!({ "maxPerMessage": 5, "maxInstructionBytes": 16384 })
    );

    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let snapshot = read_ws_event_of_type(&mut ws, "snapshot");
    assert_eq!(
        snapshot["server"]["skills"],
        json!({ "maxPerMessage": 5, "maxInstructionBytes": 16384 })
    );

    let tab_id = daemon.create_tab("claude", &home);
    let shell_tab_id = daemon.create_tab("shell", &home);

    let valid_skill = json!({
        "id": "html-artifacts",
        "name": "HTML Artifacts",
        "instructions": "Create a self-contained mobile HTML page and register it."
    });

    // Validation bounds: all invalid payloads must return 400.
    let too_many: Vec<Value> = (0..6)
        .map(|i| json!({ "id": format!("skill-{i}"), "name": format!("S{i}"), "instructions": "do" }))
        .collect();
    for bad_body in [
        json!({ "text": "hi", "skills": too_many }),
        json!({ "text": "hi", "skills": [{ "id": "BadUpper", "name": "Ok", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "-bad-lead", "name": "Ok", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "", "name": "Ok", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "a".repeat(65), "name": "Ok", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [valid_skill, valid_skill] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "   ", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "n".repeat(81), "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "Line1\nLine2", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "Ok", "instructions": "   " }] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "Ok", "instructions": "x".repeat(16385) }] }),
        // Skill alone without text or attachments must not send an empty prompt.
        json!({ "text": "   ", "skills": [valid_skill] }),
    ] {
        let (st, resp) = daemon.api(
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(bad_body),
        );
        assert_eq!(st, 400, "Expected 400, got {st}: {resp}");
    }

    // Skills alone on /interrupt without text or attachments must also return 400.
    let (st, resp) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/interrupt"),
        Some(json!({ "processQueue": true, "skills": [valid_skill] })),
    );
    assert_eq!(
        st, 400,
        "Expected 400 on interrupt with skills only: {resp}"
    );

    // Shell tabs reject skills.
    let (st, resp) = daemon.api(
        "POST",
        &format!("/api/tabs/{shell_tab_id}/messages"),
        Some(json!({ "text": "echo hi", "skills": [valid_skill] })),
    );
    assert_eq!(st, 400, "Expected 400 on shell tab with skills: {resp}");

    // Turn 1: send message with HTML Artifacts skill.
    let (st, sent1) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({
            "text": "Create a sales chart",
            "skills": [valid_skill],
        })),
    );
    assert_eq!(st, 200, "send turn 1 failed: {sent1}");
    assert_eq!(sent1["userMessage"]["text"], json!("Create a sales chart"));
    assert_eq!(
        sent1["userMessage"]["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );
    assert!(
        sent1["userMessage"]["skills"][0]
            .get("instructions")
            .is_none(),
        "wire userMessage.skills must not include instructions"
    );

    // WS message_created for user message carries lightweight skills without instructions.
    let ws_user_created = read_ws_event_of_type(&mut ws, "message_created");
    assert_eq!(ws_user_created["message"]["role"], json!("user"));
    assert_eq!(
        ws_user_created["message"]["text"],
        json!("Create a sales chart")
    );
    assert_eq!(
        ws_user_created["message"]["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );
    assert!(ws_user_created["message"]["skills"][0]
        .get("instructions")
        .is_none());

    let _ = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));
    let prompt1 = fs::read_to_string(home.join("prompt-1.txt")).unwrap();
    assert!(prompt1.contains("Create a sales chart"), "{prompt1}");
    assert!(prompt1.contains("<active_skills>"), "{prompt1}");
    assert!(
        prompt1.contains("<skill id=\"html-artifacts\" name=\"HTML Artifacts\">"),
        "{prompt1}"
    );
    assert!(
        prompt1.contains("Create a self-contained mobile HTML page and register it."),
        "{prompt1}"
    );
    assert!(prompt1.contains("</active_skills>"), "{prompt1}");

    // Turn 2: follow-up WITHOUT skills must NOT receive <active_skills> and omits `skills` field.
    let (st, sent2) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Summarize the key numbers" })),
    );
    assert_eq!(st, 200, "send turn 2 failed: {sent2}");
    assert!(
        sent2["userMessage"].get("skills").is_none(),
        "empty skills must be omitted from JSON: {}",
        sent2["userMessage"]
    );
    let _ = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));
    let prompt2 = fs::read_to_string(home.join("prompt-2.txt")).unwrap();
    assert!(prompt2.contains("Summarize the key numbers"), "{prompt2}");
    assert!(
        !prompt2.contains("<active_skills>"),
        "next-message-only skills leaked to turn 2: {prompt2}"
    );
    assert!(
        !prompt2.contains("Create a self-contained mobile HTML page"),
        "skill instructions leaked to turn 2: {prompt2}"
    );

    // Persisted messages.json keeps lightweight skills on turn 1, no instructions, and omits skills on turn 2.
    let raw_messages_json =
        fs::read_to_string(home.join(format!(".agents-term/agents_tabs/{tab_id}/messages.json")))
            .unwrap();
    assert!(
        !raw_messages_json.contains("Create a self-contained mobile HTML page"),
        "stored messages.json must not persist skill instructions"
    );

    drop(ws);
    drop(daemon);

    // Restart daemon and verify transcript metadata persists cleanly.
    let daemon2 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, transcript) = daemon2.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    let user_msgs: Vec<&Value> = transcript["messages"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|m| m["role"] == "user")
        .collect();
    assert_eq!(user_msgs.len(), 2);
    assert_eq!(user_msgs[0]["text"], json!("Create a sales chart"));
    assert_eq!(
        user_msgs[0]["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );
    assert_eq!(user_msgs[1]["text"], json!("Summarize the key numbers"));
    assert!(user_msgs[1].get("skills").is_none());

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn skills_queued_messages_merge_delete_and_interrupt_run() {
    let home = make_temp_dir("agentsterm-rs-skills-queue");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let count_file = home.join("turn-count.txt");
    fs::write(&count_file, "0").unwrap();
    let gate1 = home.join("gate-1");
    let ready1 = home.join("ready-1");
    let gate3 = home.join("gate-3");
    let ready3 = home.join("ready-3");

    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
prompt=""
while [ "$#" -gt 0 ]; do
  if [ "$1" = "--" ]; then
    shift
    if [ "$#" -gt 0 ]; then
      prompt="$1"
    fi
    break
  fi
  shift
done
c=$(cat "{count}")
c=$((c + 1))
printf '%s' "$c" > "{count}"
printf '%s' "$prompt" > "{home}/prompt-$c.txt"
if [ "$c" -eq 1 ]; then
  touch "{ready1}"
  while [ ! -f "{gate1}" ]; do
    sleep 0.05
  done
elif [ "$c" -eq 3 ]; then
  trap 'exit 130' INT TERM
  touch "{ready3}"
  while [ ! -f "{gate3}" ]; do
    sleep 0.05
  done
fi
printf '{{"type":"stream_event","session_id":"sess-q","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Done %s"}}}}}}\n' "$c"
printf '{{"type":"result","session_id":"sess-q"}}\n'
"#,
            count = count_file.display(),
            home = home.display(),
            ready1 = ready1.display(),
            gate1 = gate1.display(),
            ready3 = ready3.display(),
            gate3 = gate3.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);

    // Start turn 1 and wait until fake claude is running.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Long running turn 1" })),
    );
    assert_eq!(st, 200);
    let wait_ready = |path: &Path| {
        let deadline = Instant::now() + Duration::from_secs(10);
        while Instant::now() < deadline && !path.exists() {
            thread::sleep(Duration::from_millis(30));
        }
        assert!(path.exists(), "Timed out waiting for {}", path.display());
    };
    wait_ready(&ready1);

    // Enqueue 3 messages while turn 1 is running: Q1 (html-artifacts), Q2 (cancelled-skill), Q3 (dup html-artifacts + code-review).
    let (st, q1) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({
            "text": "First queued task",
            "skills": [{
                "id": "html-artifacts",
                "name": "HTML Artifacts",
                "instructions": "Build an interactive chart artifact."
            }]
        })),
    );
    assert_eq!(st, 200);
    assert_eq!(q1["queued"], json!(true));
    assert_eq!(
        q1["queuedMessage"]["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );
    assert!(
        q1["queuedMessage"]["skills"][0]
            .get("instructions")
            .is_none(),
        "queuedMessage.skills must not expose instructions"
    );

    let (st, q2) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({
            "text": "Cancel this queued task",
            "skills": [{
                "id": "cancelled-skill",
                "name": "Cancelled Skill",
                "instructions": "THIS MUST NEVER RUN"
            }]
        })),
    );
    assert_eq!(st, 200);
    let q2_id = q2["queuedMessage"]["id"].as_str().unwrap().to_string();

    let (st, q3) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({
            "text": "Second queued task",
            "skills": [
                {
                    "id": "html-artifacts",
                    "name": "HTML Artifacts",
                    "instructions": "Duplicate instructions should not repeat."
                },
                {
                    "id": "code-review",
                    "name": "Code Review",
                    "instructions": "Audit edge cases carefully."
                }
            ]
        })),
    );
    assert_eq!(st, 200);
    assert_eq!(q3["queued"], json!(true));

    // Delete Q2 before turn 1 completes.
    let (st, del) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}/queue/{q2_id}"), None);
    assert_eq!(st, 200);
    assert_eq!(del["ok"], json!(true));

    // Release turn 1; turn 2 should auto-drain Q1 + Q3 with merged, deduplicated skills.
    fs::write(&gate1, "go").unwrap();
    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline && !home.join("prompt-2.txt").exists() {
        thread::sleep(Duration::from_millis(40));
    }
    let transcript = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));

    let prompt2 = fs::read_to_string(home.join("prompt-2.txt")).unwrap();
    assert!(
        prompt2.contains("First queued task\n\nSecond queued task"),
        "{prompt2}"
    );
    assert_eq!(
        prompt2.matches("<skill id=\"html-artifacts\"").count(),
        1,
        "duplicate queued skill must be deduplicated: {prompt2}"
    );
    assert!(
        prompt2.contains("Build an interactive chart artifact."),
        "{prompt2}"
    );
    assert!(
        prompt2.contains("<skill id=\"code-review\" name=\"Code Review\">"),
        "{prompt2}"
    );
    assert!(prompt2.contains("Audit edge cases carefully."), "{prompt2}");
    assert!(
        !prompt2.contains("cancelled-skill") && !prompt2.contains("THIS MUST NEVER RUN"),
        "deleted queued message's skill leaked into turn 2: {prompt2}"
    );

    let user_msgs: Vec<&Value> = transcript["messages"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|m| m["role"] == "user")
        .collect();
    assert_eq!(user_msgs.len(), 2);
    assert_eq!(
        user_msgs[1]["text"],
        json!("First queued task\n\nSecond queued task")
    );
    assert_eq!(
        user_msgs[1]["skills"],
        json!([
            { "id": "html-artifacts", "name": "HTML Artifacts" },
            { "id": "code-review", "name": "Code Review" }
        ])
    );

    // Verify tabs.jsonl never persisted raw instructions.
    let raw_tabs = fs::read_to_string(home.join(".agents-term/agents_tabs/tabs.jsonl")).unwrap();
    assert!(!raw_tabs.contains("Build an interactive chart artifact."));
    assert!(!raw_tabs.contains("Audit edge cases carefully."));

    // Now test POST /api/tabs/:id/interrupt with processQueue=true + text + skills.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Interruptible turn 3" })),
    );
    assert_eq!(st, 200);
    wait_ready(&ready3);

    let (st, intr) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/interrupt"),
        Some(json!({
            "processQueue": true,
            "text": "Pivot to SVG diagram",
            "skills": [{
                "id": "html-artifacts",
                "name": "HTML Artifacts",
                "instructions": "Render a responsive SVG diagram artifact."
            }]
        })),
    );
    assert_eq!(st, 200, "interrupt failed: {intr}");

    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline && !home.join("prompt-4.txt").exists() {
        thread::sleep(Duration::from_millis(40));
    }
    let final_transcript = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));

    let prompt4 = fs::read_to_string(home.join("prompt-4.txt")).unwrap();
    assert!(prompt4.contains("Pivot to SVG diagram"), "{prompt4}");
    assert!(
        prompt4.contains("<skill id=\"html-artifacts\" name=\"HTML Artifacts\">"),
        "{prompt4}"
    );
    assert!(
        prompt4.contains("Render a responsive SVG diagram artifact."),
        "{prompt4}"
    );

    let final_user_msgs: Vec<&Value> = final_transcript["messages"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|m| m["role"] == "user")
        .collect();
    let last_user = final_user_msgs.last().unwrap();
    assert_eq!(last_user["text"], json!("Pivot to SVG diagram"));
    assert_eq!(
        last_user["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn daemon_resource_bounds_shell_output_dumps_attachments_and_pty_ws() {
    let home = make_temp_dir("agentsterm-resource-bounds");
    let work = home.join("work");
    fs::create_dir_all(&work).unwrap();
    let daemon = TestDaemon::start(&home, None);

    // 1. Runaway command-mode shell output truncates safely with a visible notice.
    let shell_tab = daemon.create_tab("shell", &work);
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{shell_tab}/messages"),
        Some(json!({ "text": "head -c 700000 /dev/zero | tr '\\0' 'A'" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&shell_tab, 2);
    let assistant_text = settled["messages"][1]["text"].as_str().unwrap_or("");
    assert!(
        assistant_text.contains("Output truncated at 512 KiB"),
        "expected truncation notice in shell output (len={})",
        assistant_text.len()
    );
    assert!(
        assistant_text.len() < 550 * 1024,
        "truncated shell message grew too large: {} bytes",
        assistant_text.len()
    );

    // 2. Debug dumps auto-prune beyond the 25-dump retention cap.
    for i in 0..27 {
        let (st, resp) = daemon.api(
            "POST",
            "/api/debug/dumps",
            Some(json!({
                "dumpId": format!("d{i:02}"),
                "createdAt": 1_770_000_000_000i64 + (i as i64) * 1000,
                "eventsNdjson": "{\"event\":\"ping\"}\n"
            })),
        );
        assert_eq!(st, 200, "dump upload {i} failed: {resp}");
    }
    let (st, list) = daemon.api("GET", "/api/debug/dumps", None);
    assert_eq!(st, 200);
    assert_eq!(list["dumps"].as_array().unwrap().len(), 25);

    // 3. Per-tab unstaged attachment quota rejects the 33rd unsent upload with 409 Conflict.
    let agent_tab = daemon.create_tab("claude", &work);
    let tiny_png: &[u8] = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR";
    for i in 0..32 {
        let (st, resp) = daemon.upload_image(&agent_tab, tiny_png);
        assert_eq!(st, 200, "upload {i} should succeed: {resp}");
    }
    let (st, over_resp) = daemon.upload_image(&agent_tab, tiny_png);
    assert_eq!(st, 409, "33rd unstaged upload must return 409: {over_resp}");

    // 4. PTY WebSocket enforces the 256 KiB max message size and keeps the daemon healthy.
    let (st, pty_tab) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "shell",
            "shellMode": "pty",
            "cwd": work.to_string_lossy()
        })),
    );
    assert_eq!(st, 200);
    let pty_tab_id = pty_tab["tab"]["id"].as_str().unwrap().to_string();
    let mut ws = TestWsClient::connect(
        daemon.port,
        &format!("/api/tabs/{pty_tab_id}/pty?afterSeq=0&cols=80&rows=24"),
        Some(&daemon.token),
    )
    .expect("connect pty ws");
    // Drain initial ready/replay_end frames before sending oversized input.
    loop {
        if let TestWsFrame::Text(txt) = ws.read_frame().unwrap() {
            if txt.contains("\"replay_end\"") {
                break;
            }
        }
    }
    let oversized = vec![b'X'; 300 * 1024];
    ws.send_binary(&oversized);
    // The server must reject the oversized message (Close frame or stream EOF).
    let mut closed = false;
    for _ in 0..16 {
        match ws.read_frame() {
            Some(TestWsFrame::Close) | None => {
                closed = true;
                break;
            }
            Some(_) => {}
        }
    }
    assert!(closed, "oversized PTY WS message must close the socket");

    // Daemon must remain healthy after rejecting the oversized frame.
    let (st, _) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

fn contains_bytes(haystack: &[u8], needle: &str) -> bool {
    haystack
        .windows(needle.len())
        .any(|window| window == needle.as_bytes())
}

fn trace_cli(home: &Path, port: u16, args: &[&str]) -> std::process::Output {
    Command::new(bin_path())
        .arg("trace")
        .args(args)
        .args(["--host", "127.0.0.1", "--port", &port.to_string()])
        .env("HOME", home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap()
}

fn only_trace_file(dir: &Path) -> PathBuf {
    let files: Vec<PathBuf> = fs::read_dir(dir)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .collect();
    assert_eq!(files.len(), 1, "{files:?}");
    assert_eq!(
        files[0].extension().and_then(|e| e.to_str()),
        Some("pftrace")
    );
    files[0].clone()
}

#[test]
fn trace_start_and_stop_record_daemon_activity_without_user_content() {
    let home = make_temp_dir("agentsterm-rs-trace");
    // This test starts and stops the recording itself.
    let daemon = TestDaemon::spawn(&home, None, None, &[]);
    let tab_id = daemon.create_tab("shell", &home);
    let trace_path = "/api/debug/trace";
    let trace_dir = home.join("my-traces");

    let (status, _, _) = daemon.api_raw("POST", trace_path, None, None);
    assert_eq!(status, 401);
    let (status, _, _) = daemon.api_raw("DELETE", trace_path, None, None);
    assert_eq!(status, 401);
    let (status, body) = daemon.api("POST", trace_path, Some(json!({ "dir": "relative" })));
    assert_eq!(status, 400, "{body}");
    let (status, body) = daemon.api("DELETE", trace_path, None);
    assert_eq!(status, 409, "{body}");
    let stop_idle = trace_cli(&home, daemon.port, &["stop"]);
    assert_eq!(stop_idle.status.code(), Some(1));

    let start = trace_cli(
        &home,
        daemon.port,
        &["start", "--dir", trace_dir.to_str().unwrap()],
    );
    let stderr = String::from_utf8_lossy(&start.stderr);
    assert!(start.status.success(), "{stderr}");
    let file = only_trace_file(&trace_dir);
    assert_eq!(
        String::from_utf8_lossy(&start.stdout).trim(),
        file.to_string_lossy()
    );
    assert_eq!(
        fs::metadata(&file).unwrap().permissions().mode() & 0o777,
        0o600
    );

    // A second recording is refused and names the file of the running one.
    let (status, body) = daemon.api("POST", trace_path, None);
    assert_eq!(status, 409, "{body}");
    assert_eq!(body["path"].as_str(), file.to_str());

    let (status, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "echo traced-secret-output" })),
    );
    assert_eq!(status, 200);
    daemon.wait_settled(&tab_id, 2);
    // Let the sampler run at least once more.
    thread::sleep(Duration::from_millis(300));

    let stop = trace_cli(&home, daemon.port, &["stop"]);
    let stderr = String::from_utf8_lossy(&stop.stderr);
    assert!(stop.status.success(), "{stderr}");
    assert!(stderr.contains("https://ui.perfetto.dev"), "{stderr}");
    assert_eq!(
        String::from_utf8_lossy(&stop.stdout).trim(),
        file.to_string_lossy()
    );

    let trace = fs::read(&file).unwrap();
    for expected in [
        "agentsterm-daemon",
        "POST /api/tabs/{id}/messages",
        "GET /api/tabs/{id}/messages",
        "http",
        "turn",
        "shell",
        "ws.broadcast",
        "memory.rss_bytes",
        "turns.active",
    ] {
        assert!(contains_bytes(&trace, expected), "trace lacks {expected:?}");
    }
    // Spans are named after route templates and carry no message content.
    assert!(!contains_bytes(&trace, &tab_id));
    assert!(!contains_bytes(&trace, "traced-secret-output"));
    // The requests that control the recording are not part of it.
    assert!(!contains_bytes(&trace, trace_path));

    // With no folder given, the trace goes to the daemon's own traces folder.
    let (status, body) = daemon.api("POST", trace_path, None);
    assert_eq!(status, 200, "{body}");
    let default_file = only_trace_file(&home.join(".agents-term").join("traces"));
    assert_eq!(body["path"].as_str(), default_file.to_str());
    let (status, body) = daemon.api("DELETE", trace_path, None);
    assert_eq!(status, 200, "{body}");
    assert_eq!(body["path"].as_str(), default_file.to_str());
    assert_eq!(body["dropped"].as_u64(), Some(0));
    assert_eq!(
        body["bytes"].as_u64(),
        Some(fs::metadata(&default_file).unwrap().len())
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn serve_trace_dir_records_from_startup_and_survives_sigkill() {
    let home = make_temp_dir("agentsterm-rs-trace-startup");
    let trace_dir = home.join("startup-traces");
    let flag = ["--trace-dir", trace_dir.to_str().unwrap()];

    let mut daemon = TestDaemon::spawn(&home, None, None, &flag);
    let file = only_trace_file(&trace_dir);
    let tab_id = daemon.create_tab("shell", &home);

    // The recording is already running, so another one cannot start.
    let (status, body) = daemon.api("POST", "/api/debug/trace", None);
    assert_eq!(status, 409, "{body}");
    assert_eq!(body["path"].as_str(), file.to_str());

    // The file is written while the daemon runs, so a killed daemon leaves its trace behind.
    let deadline = Instant::now() + Duration::from_secs(10);
    while !contains_bytes(&fs::read(&file).unwrap(), "POST /api/tabs") {
        assert!(
            Instant::now() < deadline,
            "the trace file was never written"
        );
        thread::sleep(Duration::from_millis(100));
    }
    daemon.kill_sigkill();
    drop(daemon);
    assert!(contains_bytes(
        &fs::read(&file).unwrap(),
        "memory.rss_bytes"
    ));

    // A restarted daemon records into a new file next to the old one, and a graceful stop
    // writes everything up to the end.
    let daemon = TestDaemon::spawn(&home, None, None, &flag);
    let (status, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "true" })),
    );
    assert_eq!(status, 200);
    daemon.wait_settled(&tab_id, 2);
    drop(daemon);
    let mut files: Vec<PathBuf> = fs::read_dir(&trace_dir)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .collect();
    assert_eq!(files.len(), 2, "{files:?}");
    files.retain(|f| *f != file);
    let second = fs::read(&files[0]).unwrap();
    assert!(contains_bytes(&second, "POST /api/tabs/{id}/messages"));
    assert!(contains_bytes(&second, "turn"));

    let misuse = Command::new(bin_path())
        .args(["pairing", "--trace-dir", trace_dir.to_str().unwrap()])
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap();
    assert_eq!(misuse.status.code(), Some(2));

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn info_probe_cache_avoids_repeated_gh_subprocesses_and_artifact_cache_stays_coherent() {
    let home = make_temp_dir("agentsterm-rs-info-art-cache");
    let local_bin = home.join(".local/bin");
    fs::create_dir_all(&local_bin).unwrap();
    let probe_count_file = home.join("gh-probe-count.txt");
    fs::write(&probe_count_file, "0").unwrap();

    write_exec(
        &local_bin.join("gh"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
if [ "$1" = "auth" ] && [ "$2" = "token" ]; then
  c=$(cat "{count}")
  c=$((c + 1))
  printf '%s' "$c" > "{count}"
  printf 'fake-test-token\n'
  exit 0
fi
if [ "$1" = "gist" ] && [ "$2" = "create" ]; then
  cat > /dev/null
  printf 'https://gist.github.com/octocat/a1b2c3d4e5f60718293a4b5c6d7e8f90\n'
  exit 0
fi
exit 1
"#,
            count = probe_count_file.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, None);

    // Repeated /api/info calls and WS snapshots within the TTL reuse the cached probe result.
    for _ in 0..3 {
        let (st, info) = daemon.api("GET", "/api/info", None);
        assert_eq!(st, 200);
        assert_eq!(info["artifacts"]["gistPublishAvailable"], json!(true));
    }
    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let snap = read_ws_event_of_type(&mut ws, "snapshot");
    assert_eq!(
        snap["server"]["artifacts"]["gistPublishAvailable"],
        json!(true)
    );
    assert_eq!(
        fs::read_to_string(&probe_count_file).unwrap().trim(),
        "1",
        "gh auth token should only be probed once across repeated /api/info and WS snapshot calls"
    );

    // Artifact listing cache stays coherent across create, update, gist publish, close, and revive.
    let tab_id = daemon.create_tab("shell", &home);
    let (st, msgs0) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    assert_eq!(msgs0["artifacts"].as_array().unwrap().len(), 0);

    let (st, created) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": "<h1>v1</h1>", "title": "First" })),
    );
    assert_eq!(st, 200);
    let art_id = created["artifact"]["id"].as_str().unwrap().to_string();

    let (st, msgs1) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    assert_eq!(msgs1["artifacts"].as_array().unwrap().len(), 1);
    assert_eq!(msgs1["artifacts"][0]["title"].as_str(), Some("First"));

    let (st, _) = daemon.api(
        "PUT",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}"),
        Some(json!({ "html": "<h1>v2 updated</h1>", "title": "Second" })),
    );
    assert_eq!(st, 200);

    let (st, msgs2) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    assert_eq!(msgs2["artifacts"][0]["title"].as_str(), Some("Second"));
    assert_eq!(msgs2["artifacts"][0]["bytes"].as_u64(), Some(19));

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({})),
    );
    assert_eq!(st, 200);

    let (st, msgs3) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    assert_eq!(
        msgs3["artifacts"][0]["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );

    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    let (st, revived) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200);
    assert_eq!(revived["artifacts"].as_array().unwrap().len(), 1);
    assert_eq!(revived["artifacts"][0]["title"].as_str(), Some("Second"));

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn messages_pagination_incremental_after_and_lazy_tool_details() {
    let home = make_temp_dir("agentsterm-rs-history-sync");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
printf '{"type":"assistant","session_id":"sess-tools","message":{"content":[{"type":"tool_use","id":"tool_big","name":"Bash","input":{"command":"cargo test --workspace","description":"Run test suite"}}]}}\n'
printf '{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"tool_big","content":"FULL_TOOL_OUTPUT_PAYLOAD_12345"}]}}\n'
printf '{"type":"stream_event","session_id":"sess-tools","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"All tests passed."}}}\n'
"#,
    );
    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();

    // Run 2 turns so there are 4 messages total (2 user + 2 assistant with tool calls).
    for prompt in ["turn one", "turn two"] {
        let (st, _) = daemon.api(
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(json!({ "text": prompt })),
        );
        assert_eq!(st, 200);
        daemon.wait_settled(&tab_id, 2);
    }

    // Drain WS frames and verify tool_update / message_updated strip inputJson & output.
    let mut saw_tool_update = false;
    let mut saw_message_updated_with_tool = false;
    for _ in 0..80 {
        let Some(frame) = ws.read_frame() else {
            break;
        };
        let TestWsFrame::Text(txt) = frame else {
            continue;
        };
        let Ok(ev) = serde_json::from_str::<Value>(&txt) else {
            continue;
        };
        match ev["type"].as_str() {
            Some("tool_update") => {
                saw_tool_update = true;
                assert_eq!(ev["toolCall"]["hasDetails"].as_bool(), Some(true));
                assert!(ev["toolCall"].get("inputJson").is_none());
                assert!(ev["toolCall"].get("output").is_none());
                assert_eq!(
                    ev["toolCall"]["inputSummary"].as_str(),
                    Some("Run test suite")
                );
            }
            Some("message_updated") => {
                if let Some(tcs) = ev["message"]["toolCalls"].as_array() {
                    if !tcs.is_empty() {
                        saw_message_updated_with_tool = true;
                        assert_eq!(tcs[0]["hasDetails"].as_bool(), Some(true));
                        assert!(tcs[0].get("inputJson").is_none());
                        assert!(tcs[0].get("output").is_none());
                    }
                }
            }
            _ => {}
        }
    }
    assert!(saw_tool_update, "expected tool_update WS frame");
    assert!(
        saw_message_updated_with_tool,
        "expected message_updated WS frame with stripped toolCalls"
    );

    // Latest page of 2 out of 4 messages.
    let (st, page1) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages?limit=2"), None);
    assert_eq!(st, 200);
    assert_eq!(page1["totalCount"].as_u64(), Some(4));
    assert_eq!(page1["hasMore"].as_bool(), Some(true));
    assert_eq!(page1["incremental"].as_bool(), Some(false));
    assert_eq!(page1["tab"]["messageCount"].as_u64(), Some(4));
    let p1_msgs = page1["messages"].as_array().unwrap();
    assert_eq!(p1_msgs.len(), 2);
    let oldest_in_p1 = p1_msgs[0]["id"].as_str().unwrap().to_string();
    let newest_in_p1 = p1_msgs[1]["id"].as_str().unwrap().to_string();
    assert_eq!(
        page1["tab"]["lastMessageId"].as_str(),
        Some(newest_in_p1.as_str())
    );

    // Tool call in list response is stripped with hasDetails = true.
    let list_tool = &p1_msgs[1]["toolCalls"][0];
    assert_eq!(list_tool["id"].as_str(), Some("tool_big"));
    assert_eq!(list_tool["hasDetails"].as_bool(), Some(true));
    assert!(list_tool.get("inputJson").is_none());
    assert!(list_tool.get("output").is_none());

    // On-demand tool detail endpoint returns full inputJson and output.
    let (st, detail) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/messages/{newest_in_p1}/tools/tool_big"),
        None,
    );
    assert_eq!(st, 200, "{detail}");
    assert_eq!(detail["toolCall"]["hasDetails"].as_bool(), Some(true));
    assert!(detail["toolCall"]["inputJson"]
        .as_str()
        .unwrap()
        .contains("cargo test --workspace"));
    assert_eq!(
        detail["toolCall"]["output"].as_str(),
        Some("FULL_TOOL_OUTPUT_PAYLOAD_12345")
    );
    let (st, _) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/messages/{newest_in_p1}/tools/missing"),
        None,
    );
    assert_eq!(st, 404);

    // Backward pagination before oldest_in_p1 returns the first 2 messages.
    let (st, page0) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/messages?before={oldest_in_p1}&limit=2"),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(page0["hasMore"].as_bool(), Some(false));
    assert_eq!(page0["messages"].as_array().unwrap().len(), 2);

    // Incremental catch-up after newest_in_p1 returns empty messages with incremental = true.
    let (st, delta) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/messages?after={newest_in_p1}&limit=20"),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(delta["incremental"].as_bool(), Some(true));
    assert!(delta["messages"].as_array().unwrap().is_empty());

    // Revive closed tab also strips tool details and includes pagination metadata.
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    let (st, revived) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200);
    assert_eq!(revived["totalCount"].as_u64(), Some(4));
    assert_eq!(revived["hasMore"].as_bool(), Some(false));
    let revived_tool = &revived["messages"][1]["toolCalls"][0];
    assert_eq!(revived_tool["hasDetails"].as_bool(), Some(true));
    assert!(revived_tool.get("inputJson").is_none());
    assert!(revived_tool.get("output").is_none());

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

fn send_http_with_headers(
    port: u16,
    method: &str,
    path: &str,
    headers: &[(&str, &str)],
    body: Option<&[u8]>,
) -> (u16, Value) {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).expect("connect http");
    stream
        .set_read_timeout(Some(Duration::from_secs(10)))
        .unwrap();
    let mut req =
        format!("{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n");
    for (name, value) in headers {
        req.push_str(&format!("{name}: {value}\r\n"));
    }
    if let Some(bytes) = body {
        req.push_str(&format!("Content-Length: {}\r\n", bytes.len()));
    }
    req.push_str("\r\n");
    stream.write_all(req.as_bytes()).unwrap();
    if let Some(bytes) = body {
        stream.write_all(bytes).unwrap();
    }
    stream.flush().unwrap();

    let mut raw = String::new();
    stream.read_to_string(&mut raw).unwrap();
    let (head, body_str) = raw.split_once("\r\n\r\n").expect("HTTP response head");
    let status: u16 = head
        .lines()
        .next()
        .unwrap()
        .split_whitespace()
        .nth(1)
        .unwrap()
        .parse()
        .unwrap();
    let parsed = serde_json::from_str(body_str).unwrap_or(Value::Null);
    (status, parsed)
}

#[test]
fn ws_rejects_query_token_and_origin_and_json_content_type_enforced() {
    let home = make_temp_dir("http-auth-origin-ct");
    let daemon = TestDaemon::start(&home, None);
    let auth_header = format!("Bearer {}", daemon.token);

    // 1. /ws rejects ?token=<valid> without Authorization header (401), accepts Bearer header.
    assert_eq!(
        TestWsClient::connect(daemon.port, &format!("/ws?token={}", daemon.token), None).err(),
        Some(401),
        "/ws must reject ?token= query-parameter auth"
    );
    let mut ok_ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token))
        .expect("/ws with Authorization header should connect");
    drop(ok_ws.read_frame());
    drop(ok_ws);

    // Create a PTY shell tab and an agent tab for endpoint checks.
    let (st, pty_created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "shellMode": "pty" })),
    );
    assert_eq!(st, 200, "{pty_created}");
    let pty_tab_id = pty_created["tab"]["id"].as_str().unwrap().to_string();

    let (st, agent_created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "title": "CT Test" })),
    );
    assert_eq!(st, 200, "{agent_created}");
    let agent_tab_id = agent_created["tab"]["id"].as_str().unwrap().to_string();

    // /api/tabs/:id/pty also rejects ?token=<valid> without Authorization header (401).
    assert_eq!(
        TestWsClient::connect(
            daemon.port,
            &format!("/api/tabs/{pty_tab_id}/pty?token={}", daemon.token),
            None,
        )
        .err(),
        Some(401),
        "PTY WS must reject ?token= query-parameter auth"
    );

    // 2. Browser Origin and cross-site/same-site Sec-Fetch-Site headers return 403 on HTTP & WS
    //    (even when unauthenticated or with a valid bearer token).
    for (hdr_name, hdr_val) in [
        ("Origin", "https://evil.example"),
        ("Origin", "null"),
        ("Sec-Fetch-Site", "cross-site"),
        ("Sec-Fetch-Site", "same-site"),
    ] {
        // REST GET with valid auth -> 403
        let (st, _) = send_http_with_headers(
            daemon.port,
            "GET",
            "/api/info",
            &[("Authorization", &auth_header), (hdr_name, hdr_val)],
            None,
        );
        assert_eq!(
            st, 403,
            "GET /api/info with {hdr_name}: {hdr_val} should 403"
        );

        // REST POST without auth -> 403 (middleware runs before auth)
        let (st, _) = send_http_with_headers(
            daemon.port,
            "POST",
            "/api/tabs",
            &[(hdr_name, hdr_val), ("Content-Type", "application/json")],
            Some(br#"{"agent":"shell"}"#),
        );
        assert_eq!(
            st, 403,
            "POST /api/tabs with {hdr_name}: {hdr_val} should 403"
        );

        // Main /ws upgrade with valid auth -> 403
        assert_eq!(
            TestWsClient::connect_with_headers(
                daemon.port,
                "/ws",
                Some(&daemon.token),
                &[(hdr_name, hdr_val)],
            )
            .err(),
            Some(403),
            "/ws with {hdr_name}: {hdr_val} should 403"
        );

        // PTY WS upgrade with valid auth -> 403
        assert_eq!(
            TestWsClient::connect_with_headers(
                daemon.port,
                &format!("/api/tabs/{pty_tab_id}/pty"),
                Some(&daemon.token),
                &[(hdr_name, hdr_val)],
            )
            .err(),
            Some(403),
            "PTY WS with {hdr_name}: {hdr_val} should 403"
        );
    }

    // 3. JSON Content-Type enforcement: non-JSON or missing Content-Type on non-empty POST/PATCH -> 415.
    let tab_body = br#"{"agent":"shell","title":"Rejected"}"#;
    for ct in [
        Some("text/plain"),
        Some("application/x-www-form-urlencoded"),
        None,
    ] {
        let mut hdrs = vec![("Authorization", auth_header.as_str())];
        if let Some(c) = ct {
            hdrs.push(("Content-Type", c));
        }
        let (st, _) =
            send_http_with_headers(daemon.port, "POST", "/api/tabs", &hdrs, Some(tab_body));
        assert_eq!(
            st, 415,
            "POST /api/tabs with Content-Type {ct:?} should 415"
        );
    }

    let (st, _) = send_http_with_headers(
        daemon.port,
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "text/plain"),
        ],
        Some(br#"{"title":"Evil"}"#),
    );
    assert_eq!(st, 415, "PATCH /api/tabs/:id with text/plain should 415");

    let (st, _) = send_http_with_headers(
        daemon.port,
        "POST",
        &format!("/api/tabs/{agent_tab_id}/artifacts"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "text/plain"),
        ],
        Some(br#"{"html":"<h1>x</h1>"}"#),
    );
    assert_eq!(
        st, 415,
        "POST /api/tabs/:id/artifacts with text/plain should 415"
    );

    // Valid application/json (with charset parameter and mixed case) succeeds with 200.
    let (st, patched) = send_http_with_headers(
        daemon.port,
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "Application/JSON; charset=utf-8"),
        ],
        Some(br#"{"title":"Renamed"}"#),
    );
    assert_eq!(
        st, 200,
        "PATCH with application/json; charset=utf-8 should 200: {patched}"
    );
    assert_eq!(patched["tab"]["title"].as_str(), Some("Renamed"));

    // Empty-body POST endpoints still allow omitted Content-Type and reject text/plain.
    let (st, _) = send_http_with_headers(
        daemon.port,
        "POST",
        &format!("/api/tabs/{agent_tab_id}/read"),
        &[("Authorization", &auth_header)],
        None,
    );
    assert_eq!(st, 200, "empty POST /read without Content-Type should 200");
    let (st, _) = send_http_with_headers(
        daemon.port,
        "POST",
        &format!("/api/tabs/{agent_tab_id}/read"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "text/plain"),
        ],
        None,
    );
    assert_eq!(st, 415, "POST /read with text/plain should 415");

    // Non-JSON binary attachment upload still succeeds with image/png.
    let tiny_png = fake_png(7, 128);
    let (st, uploaded) = send_http_with_headers(
        daemon.port,
        "POST",
        &format!("/api/tabs/{agent_tab_id}/attachments"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "image/png"),
        ],
        Some(&tiny_png),
    );
    assert_eq!(
        st, 200,
        "binary image attachment upload must remain 200: {uploaded}"
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn harness_cli_injection_guards_and_codex_resume_sandbox() {
    let home = make_temp_dir("agentsterm-rs-harness-sec");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let claude_argv_log = home.join("claude-argv.log");
    let codex_argv_log = home.join("codex-argv.log");

    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
for a in "$@"; do
  printf '%s\n' "$a" >> "{log}"
done
printf '===END===\n' >> "{log}"
printf '{{"type":"stream_event","session_id":"sess-sec-1","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"ok"}}}}}}\n'
printf '{{"type":"result","session_id":"sess-sec-1"}}\n'
"#,
            log = claude_argv_log.display()
        ),
    );
    write_exec(
        &fake_bin.join("codex"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
for a in "$@"; do
  printf '%s\n' "$a" >> "{log}"
done
printf '===END===\n' >> "{log}"
printf '{{"type":"thread.started","thread_id":"thread-sec-1"}}\n'
printf '{{"type":"item.completed","item":{{"id":"m1","type":"agent_message","text":"ok"}}}}\n'
printf '{{"type":"turn.completed","usage":{{"input_tokens":5,"output_tokens":5}}}}\n'
"#,
            log = codex_argv_log.display()
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));

    // HTTP endpoints reject dash-prefixed and control-char model names with 400.
    let (st, _) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "model": "--dangerously-skip-permissions",
        })),
    );
    assert_eq!(st, 400);

    // Claude plan tab with dash-prefixed prompt places `--` before the prompt.
    let (st, created_claude) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "permissionMode": "plan",
        })),
    );
    assert_eq!(st, 200);
    let claude_tab = created_claude["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{claude_tab}"),
        Some(json!({ "model": "opus\n--bad" })),
    );
    assert_eq!(st, 400);

    // Send a first normal turn so turn 2 sends the raw dash-prefixed prompt without task-summary padding.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{claude_tab}/messages"),
        Some(json!({ "text": "first turn" })),
    );
    assert_eq!(st, 200);
    daemon.wait_settled(&claude_tab, 2);

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{claude_tab}/messages"),
        Some(json!({ "text": "--dangerously-skip-permissions" })),
    );
    assert_eq!(st, 200);
    daemon.wait_settled(&claude_tab, 4);

    let claude_log = fs::read_to_string(&claude_argv_log).unwrap();
    let claude_turn2: Vec<&str> = claude_log
        .split("===END===\n")
        .nth(1)
        .unwrap()
        .lines()
        .collect();
    let dash_pos = claude_turn2.iter().position(|&a| a == "--").unwrap();
    assert_eq!(claude_turn2[dash_pos + 1], "--dangerously-skip-permissions");
    assert!(
        !claude_turn2[..dash_pos].contains(&"--dangerously-skip-permissions"),
        "flag leaked before `--`: {claude_turn2:?}"
    );

    // Codex tab starts in full-access, then downgrades to plan on resume:
    // turn 2 must explicitly enforce `-c sandbox_mode="read-only"` and `--` before positional args.
    let (st, created_codex) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "codex",
            "cwd": home.to_string_lossy(),
            "permissionMode": "full-access",
        })),
    );
    assert_eq!(st, 200);
    let codex_tab = created_codex["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{codex_tab}/messages"),
        Some(json!({ "text": "start codex" })),
    );
    assert_eq!(st, 200);
    daemon.wait_settled(&codex_tab, 2);

    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{codex_tab}"),
        Some(json!({ "permissionMode": "plan" })),
    );
    assert_eq!(st, 200);

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{codex_tab}/messages"),
        Some(json!({ "text": "- fix bug" })),
    );
    assert_eq!(st, 200);
    daemon.wait_settled(&codex_tab, 4);

    let codex_log = fs::read_to_string(&codex_argv_log).unwrap();
    let codex_turn2: Vec<&str> = codex_log
        .split("===END===\n")
        .nth(1)
        .unwrap()
        .lines()
        .collect();
    assert!(
        codex_turn2
            .windows(2)
            .any(|w| w == ["-c", "sandbox_mode=\"read-only\""]),
        "resumed codex plan turn must enforce read-only sandbox: {codex_turn2:?}"
    );
    assert!(
        !codex_turn2.contains(&"--dangerously-bypass-approvals-and-sandbox"),
        "downgraded codex tab must not bypass sandbox: {codex_turn2:?}"
    );
    let codex_dash_pos = codex_turn2.iter().position(|&a| a == "--").unwrap();
    assert_eq!(
        &codex_turn2[codex_dash_pos..],
        ["--", "thread-sec-1", "- fix bug"]
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn issue_186_ws_emits_tab_status_and_skips_redundant_read_broadcast() {
    let home = make_temp_dir("agentsterm-rs-186");
    let daemon = TestDaemon::start(&home, None);

    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "shell",
            "title": "Status Test",
            "cwd": home.to_string_lossy(),
        })),
    );
    assert_eq!(st, 200, "{created}");
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let mut ws =
        TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).expect("connect /ws");
    // Drain initial snapshot.
    let snap = ws.read_frame().expect("snapshot frame");
    assert!(matches!(snap, TestWsFrame::Text(ref t) if t.contains("\"type\":\"snapshot\"")));

    // Send a short shell command and capture WS frames until the tab settles back to idle.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "echo hi-186" })),
    );
    assert_eq!(st, 200);

    let mut saw_tab_status = false;
    let mut saw_settled_tab_updated = false;
    let deadline = Instant::now() + Duration::from_secs(10);
    ws.stream
        .set_read_timeout(Some(Duration::from_millis(250)))
        .unwrap();
    while Instant::now() < deadline && !saw_settled_tab_updated {
        if let Some(TestWsFrame::Text(raw)) = ws.read_frame() {
            let v: Value = serde_json::from_str(&raw).unwrap();
            match v["type"].as_str() {
                Some("tab_status") if v["tabId"].as_str() == Some(tab_id.as_str()) => {
                    assert_eq!(v["status"].as_str(), Some("working"));
                    assert!(
                        v["statusDetail"]
                            .as_str()
                            .unwrap_or("")
                            .contains("echo hi-186"),
                        "unexpected tab_status detail: {v}"
                    );
                    assert!(v.get("tab").is_none(), "tab_status must not embed full tab");
                    saw_tab_status = true;
                }
                Some("tab_updated")
                    if v["tab"]["id"].as_str() == Some(tab_id.as_str())
                        && v["tab"]["status"].as_str() == Some("idle") =>
                {
                    saw_settled_tab_updated = true;
                }
                _ => {}
            }
        }
    }
    assert!(
        saw_tab_status,
        "expected lightweight tab_status frame during shell turn"
    );
    assert!(
        saw_settled_tab_updated,
        "expected final tab_updated when shell turn settled"
    );

    // First POST /read clears unread=true and broadcasts tab_updated.
    let (st, _) = daemon.api("POST", &format!("/api/tabs/{tab_id}/read"), None);
    assert_eq!(st, 200);
    let mut saw_read_update = false;
    let read_deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < read_deadline && !saw_read_update {
        if let Some(TestWsFrame::Text(raw)) = ws.read_frame() {
            let v: Value = serde_json::from_str(&raw).unwrap();
            if v["type"].as_str() == Some("tab_updated")
                && v["tab"]["id"].as_str() == Some(tab_id.as_str())
                && v["tab"]["unread"].as_bool() == Some(false)
            {
                saw_read_update = true;
            }
        }
    }
    assert!(saw_read_update, "first /read must broadcast tab_updated");

    // Second POST /read on already-read tab must NOT broadcast a redundant tab_updated.
    let (st, _) = daemon.api("POST", &format!("/api/tabs/{tab_id}/read"), None);
    assert_eq!(st, 200);
    ws.stream
        .set_read_timeout(Some(Duration::from_millis(300)))
        .unwrap();
    if let Some(TestWsFrame::Text(raw)) = ws.read_frame() {
        let v: Value = serde_json::from_str(&raw).unwrap();
        assert_ne!(
            v["type"].as_str(),
            Some("tab_updated"),
            "second /read on already-read tab must not broadcast tab_updated: {v}"
        );
    }

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn patch_tab_pins_unpins_preserves_across_partial_patch_and_clears_on_close() {
    let home = make_temp_dir("agentsterm-rs-pin-tab");
    let daemon = TestDaemon::start(&home, None);
    let tab_id = daemon.create_tab("claude", &home);

    // New tabs start unpinned.
    let (st, list) = daemon.api("GET", "/api/tabs", None);
    assert_eq!(st, 200);
    assert_eq!(list["tabs"][0]["pinned"].as_bool(), Some(false));

    // Pin the tab via PATCH.
    let (st, resp) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(resp["tab"]["pinned"].as_bool(), Some(true));

    // Partial PATCH (rename only) preserves pinned=true.
    let (st, resp) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "title": "Pinned Agent" })),
    );
    assert_eq!(st, 200);
    assert_eq!(resp["tab"]["title"].as_str(), Some("Pinned Agent"));
    assert_eq!(resp["tab"]["pinned"].as_bool(), Some(true));

    // Unpin via PATCH.
    let (st, resp) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "pinned": false })),
    );
    assert_eq!(st, 200);
    assert_eq!(resp["tab"]["pinned"].as_bool(), Some(false));

    // Re-pin, then close & revive: revived tab must be unpinned.
    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 200);
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    let (st, revived) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200);
    assert_eq!(revived["tab"]["pinned"].as_bool(), Some(false));

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
