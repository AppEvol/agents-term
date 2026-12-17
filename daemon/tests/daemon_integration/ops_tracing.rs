use crate::helpers::*;
use serde_json::json;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::thread;
use std::time::{Duration, Instant};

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
fn host_health_records_history_and_pushes_only_to_subscribed_clients() {
    let home = make_temp_dir("agentsterm-host-health");
    let daemon = crate::common::daemon::DaemonBuilder::new(&home)
        .env("AGENTSTERM_HEALTH_HISTORY_INTERVAL_MS", "150")
        .env("AGENTSTERM_HEALTH_LIVE_INTERVAL_MS", "80")
        .start();

    // Wait past the 500ms warm-up + at least two history buckets.
    thread::sleep(Duration::from_millis(900));

    let mut ws =
        TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).expect("connect /ws");
    let snap = read_ws_event_of_type(&mut ws, "snapshot");
    let snap_health = &snap["hostHealth"];
    assert!(
        snap_health.is_object(),
        "snapshot should carry initial hostHealth after warm-up: {snap}"
    );
    assert!(snap_health["cpuCores"].as_u64().unwrap_or(0) >= 1);
    assert!(snap_health["memoryTotalBytes"].as_u64().unwrap_or(0) > 0);
    assert_eq!(snap_health["historyIntervalSecs"].as_u64(), Some(180));
    assert_eq!(snap_health["historyWindowSecs"].as_u64(), Some(21_600));
    let initial_history_len = snap_health["history"].as_array().map_or(0, Vec::len);
    assert!(
        initial_history_len >= 2,
        "expected >= 2 history buckets recorded while unsubscribed, got {initial_history_len}"
    );

    // Unsubscribed client must not receive unsolicited host_health pushes.
    ws.stream
        .set_read_timeout(Some(Duration::from_millis(50)))
        .unwrap();
    let deadline = Instant::now() + Duration::from_millis(350);
    while Instant::now() < deadline {
        if let Some(TestWsFrame::Text(txt)) = ws.read_frame() {
            let val: serde_json::Value = serde_json::from_str(&txt).unwrap();
            assert_ne!(
                val["type"].as_str(),
                Some("host_health"),
                "unsubscribed client should not receive host_health frames"
            );
        }
    }
    ws.stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();

    // Subscribing immediately pushes a host_health frame with full history, then live ticks.
    ws.send_text(&json!({ "type": "host_health_subscribe", "enabled": true }).to_string());
    let first_push = read_ws_event_of_type(&mut ws, "host_health");
    assert!(
        first_push["health"]["history"].as_array().is_some(),
        "initial subscribe response should include history: {first_push}"
    );
    let second_push = read_ws_event_of_type(&mut ws, "host_health");
    assert!(
        second_push["health"]["sampledAt"].as_i64().unwrap_or(0)
            >= first_push["health"]["sampledAt"].as_i64().unwrap_or(0),
        "live push should advance sampledAt"
    );

    // Unsubscribing stops further host_health pushes.
    ws.send_text(&json!({ "type": "host_health_subscribe", "enabled": false }).to_string());
    // Drain any in-flight frame sent before the daemon processed unsubscribe.
    thread::sleep(Duration::from_millis(200));
    ws.stream
        .set_read_timeout(Some(Duration::from_millis(30)))
        .unwrap();
    while ws.read_frame().is_some() {}
    let quiet_until = Instant::now() + Duration::from_millis(350);
    while Instant::now() < quiet_until {
        if let Some(TestWsFrame::Text(txt)) = ws.read_frame() {
            let val: serde_json::Value = serde_json::from_str(&txt).unwrap();
            assert_ne!(
                val["type"].as_str(),
                Some("host_health"),
                "client should stop receiving host_health frames after unsubscribe"
            );
        }
    }

    // On-demand details endpoint returns load averages, swap, uptime, and top processes.
    let (st, details) = daemon.api("GET", "/api/system/health", None);
    assert_eq!(st, 200, "GET /api/system/health failed: {details}");
    assert!(details["health"]["cpuCores"].as_u64().unwrap_or(0) >= 1);
    assert!(details["health"]["history"].as_array().is_some());
    assert!(details["diskTotalBytes"].as_u64().unwrap_or(0) > 0);
    assert!(details["uptimeSecs"].as_u64().unwrap_or(0) > 0);
    assert!(
        !details["topMemoryProcesses"]
            .as_array()
            .unwrap_or(&Vec::new())
            .is_empty(),
        "expected topMemoryProcesses to list at least the daemon itself: {details}"
    );
    assert!(
        !details["topCpuProcesses"]
            .as_array()
            .unwrap_or(&Vec::new())
            .is_empty(),
        "expected topCpuProcesses to be populated: {details}"
    );

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
