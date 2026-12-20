#![cfg(target_os = "linux")]
#![allow(clippy::too_many_lines)]

mod common;

use common::daemon::{DaemonBuilder, TestDaemon};
use common::ws::{TestWsClient, TestWsFrame};
use common::{make_temp_dir, write_exec};
use serde_json::{json, Value};
use std::fs;
use std::ops::Deref;
use std::path::Path;
use std::thread;
use std::time::{Duration, Instant};

const MAX_CLOSED_TABS: usize = 50;
/// Exceeds `MAX_CLOSED_TABS` so closed-tab retention, Tokio pools, and allocator arenas reach
/// steady state before the baseline is captured.
const WARMUP_BATCHES: usize = 14;
/// 30 batches * 4 tabs/batch = 120 tabs/PTYs (plus warmup = 176 total cycles).
const SOAK_BATCHES: usize = 30;
/// Allow minimal slack for transient runtime bookkeeping FDs while still catching any per-tab,
/// per-PTY, or per-WebSocket leak across 120 cycles.
const MAX_FD_DRIFT: usize = 2;
/// Maximum allowed VmRSS growth over the warmed steady-state baseline across 120 cycles.
/// A per-PTY ring-buffer (2 MiB) or per-tab leak would exceed this by an order of magnitude.
const MAX_RSS_GROWTH_KIB: usize = 16 * 1024;

/// Fast fake `claude` CLI harness: streams multiple text deltas, a tool call, and usage stats.
/// Prompts containing `STREAM_FOREVER` stream continuously until terminated so mid-stream tab
/// deletion is exercised.
fn write_fake_claude(fake_bin: &Path) {
    fs::create_dir_all(fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
# Model query (`claude -p --input-format ...`): nothing to list, the daemon uses local files.
case "${1:-} ${2:-}" in "-p --input-format") exit 0 ;; esac
case "$*" in
  *"STREAM_FOREVER"*)
    printf '{"type":"stream_event","session_id":"sess-soak","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"streaming-start "}}}\n'
    i=0
    while [ "$i" -lt 200 ]; do
      printf '{"type":"stream_event","session_id":"sess-soak","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"chunk-%d "}}}\n' "$i"
      sleep 0.05
      i=$((i + 1))
    done
    ;;
  *)
    printf '{"type":"assistant","session_id":"sess-soak","message":{"id":"m1","role":"assistant","model":"claude-sonnet-4-5","content":[{"type":"tool_use","id":"tu_1","name":"Bash","input":{"command":"echo soak"}}]}}\n'
    printf '{"type":"user","session_id":"sess-soak","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tu_1","content":"soak-output"}]}}\n'
    printf '{"type":"stream_event","session_id":"sess-soak","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Chunk one. "}}}\n'
    printf '{"type":"stream_event","session_id":"sess-soak","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Chunk two with enough payload bytes to exercise store persistence and pruning cleanly."}}}\n'
    printf '{"type":"result","subtype":"success","session_id":"sess-soak","total_cost_usd":0.001,"usage":{"input_tokens":10,"output_tokens":20}}\n'
    ;;
esac
"#,
    );
}

struct SoakDaemon(TestDaemon);

impl Deref for SoakDaemon {
    type Target = TestDaemon;

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl SoakDaemon {
    /// Starts the daemon without `--trace-dir` so CI's Perfetto trace buffer does not inflate
    /// `VmRSS` during the soak.
    fn start(home: &Path, extra_bin: &Path) -> Self {
        Self(
            DaemonBuilder::new(home)
                .extra_bin(extra_bin)
                .with_trace_args(false)
                .assert_timestamp(false)
                .start(),
        )
    }

    fn create_tab(&self, body: Value) -> String {
        let (st, resp) = self.api("POST", "/api/tabs", Some(body));
        assert_eq!(st, 200, "create_tab failed: {resp}");
        resp["tab"]["id"].as_str().unwrap().to_string()
    }

    fn upload_tiny_png(&self, tab_id: &str) {
        let png: &[u8] = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR";
        let (status, _) = self.upload_image(tab_id, png);
        assert_eq!(status, 200, "upload_tiny_png({tab_id}) failed");
    }

    fn delete_tab(&self, tab_id: &str) {
        let (st, resp) = self.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
        assert_eq!(st, 200, "delete_tab({tab_id}) failed: {resp}");
    }

    fn wait_settled(&self, tab_id: &str, expected_msg_count: usize) {
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            let (st, resp) = self.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
            assert_eq!(st, 200, "get messages({tab_id}) failed: {resp}");
            let count = resp["messages"].as_array().map(Vec::len).unwrap_or(0);
            let status = resp["tab"]["status"].as_str().unwrap_or("");
            if count >= expected_msg_count && status != "working" {
                return;
            }
            assert!(
                Instant::now() < deadline,
                "Tab {tab_id} did not settle: status={status} msgs={count}"
            );
            thread::sleep(Duration::from_millis(15));
        }
    }

    fn wait_streaming_started(&self, tab_id: &str) {
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            let (st, resp) = self.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
            assert_eq!(st, 200);
            let has_text = resp["messages"]
                .as_array()
                .and_then(|arr| arr.last())
                .and_then(|m| m["text"].as_str())
                .is_some_and(|t| t.contains("streaming-start"));
            if has_text {
                return;
            }
            assert!(
                Instant::now() < deadline,
                "Tab {tab_id} never started streaming: {resp}"
            );
            thread::sleep(Duration::from_millis(15));
        }
    }
}

fn connect_ws(port: u16, path_and_query: &str, token: &str, enable_deflate: bool) -> TestWsClient {
    let client = if enable_deflate {
        TestWsClient::connect_with_deflate(port, path_and_query, Some(token))
    } else {
        TestWsClient::connect(port, path_and_query, Some(token))
    }
    .unwrap_or_else(|st| panic!("WS upgrade failed for {path_and_query}: status {st}"));
    if enable_deflate {
        assert!(
            client
                .negotiated_extensions()
                .is_some_and(|ext| ext.contains("permessage-deflate")),
            "expected permessage-deflate negotiation for {path_and_query}"
        );
    }
    client
}

fn drain_pty_until_replay_end(ws: &mut TestWsClient) {
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        match ws.read_frame() {
            Some(TestWsFrame::Text(s)) => {
                if s.contains("\"replay_end\"") {
                    return;
                }
            }
            Some(TestWsFrame::Binary(_)) => {}
            other => panic!(
                "unexpected PTY frame before replay_end: {}",
                matches!(other, Some(TestWsFrame::Close))
            ),
        }
    }
    panic!("timed out waiting for PTY replay_end");
}

fn read_pty_until_contains(ws: &mut TestWsClient, needle: &str) -> String {
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut text = String::new();
    while Instant::now() < deadline {
        if let Some(TestWsFrame::Binary(frame)) = ws.read_frame() {
            if frame.len() > 8 {
                text.push_str(&String::from_utf8_lossy(&frame[8..]));
                if text.contains(needle) {
                    return text;
                }
            }
        }
    }
    panic!("timed out waiting for PTY output {needle:?}; got {text:?}");
}

fn wait_pid_exited(pid: u32) {
    let proc_path = format!("/proc/{pid}");
    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline {
        let Ok(stat) = fs::read_to_string(format!("{proc_path}/stat")) else {
            return;
        };
        if let Some(rparen) = stat.rfind(')') {
            let state = stat
                .get(rparen + 2..)
                .and_then(|s| s.split_whitespace().next());
            if state == Some("Z") {
                thread::sleep(Duration::from_millis(20));
                continue;
            }
        }
        thread::sleep(Duration::from_millis(20));
    }
    panic!("PTY background child pid {pid} is still alive after tab deletion");
}

fn read_pty_until_exit(ws: &mut TestWsClient) {
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        match ws.read_frame() {
            Some(TestWsFrame::Text(s)) if s.contains("\"type\":\"exit\"") => return,
            Some(TestWsFrame::Binary(_)) | Some(TestWsFrame::Text(_)) => {}
            _ => break,
        }
    }
    panic!("timed out waiting for PTY exit frame");
}

#[derive(Debug, Clone)]
struct ProcSnapshot {
    fd_count: usize,
    live_children: usize,
    zombie_children: usize,
    vm_rss_kib: usize,
    tab_dirs: usize,
    shell_tmp_dirs: usize,
}

fn open_fd_count(pid: u32) -> usize {
    fs::read_dir(format!("/proc/{pid}/fd"))
        .expect("read /proc/<pid>/fd")
        .count()
}

fn describe_open_fds(pid: u32) -> Vec<String> {
    let mut entries = Vec::new();
    if let Ok(rd) = fs::read_dir(format!("/proc/{pid}/fd")) {
        for entry in rd.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            let target = fs::read_link(entry.path())
                .map(|p| p.display().to_string())
                .unwrap_or_else(|_| "<unreadable>".to_string());
            entries.push(format!("{name} -> {target}"));
        }
    }
    entries.sort();
    entries
}

fn direct_children(daemon_pid: u32) -> (usize, usize, Vec<String>) {
    let mut live = 0usize;
    let mut zombies = 0usize;
    let mut details = Vec::new();
    let Ok(rd) = fs::read_dir("/proc") else {
        return (0, 0, details);
    };
    for entry in rd.flatten() {
        let name = entry.file_name();
        let Some(name_str) = name.to_str() else {
            continue;
        };
        if !name_str.bytes().all(|b| b.is_ascii_digit()) {
            continue;
        }
        let Ok(stat) = fs::read_to_string(entry.path().join("stat")) else {
            continue;
        };
        let Some(rparen) = stat.rfind(')') else {
            continue;
        };
        let after = stat.get(rparen + 2..).unwrap_or("");
        let mut fields = after.split_whitespace();
        let Some(state) = fields.next() else {
            continue;
        };
        let Some(ppid_str) = fields.next() else {
            continue;
        };
        if ppid_str.parse::<u32>().ok() == Some(daemon_pid) {
            if state == "Z" {
                zombies += 1;
            } else {
                live += 1;
            }
            let comm = stat
                .find('(')
                .map(|lp| &stat[lp + 1..rparen])
                .unwrap_or("?");
            details.push(format!("pid={name_str} state={state} comm={comm}"));
        }
    }
    (live, zombies, details)
}

fn vm_rss_kib(pid: u32) -> usize {
    let status =
        fs::read_to_string(format!("/proc/{pid}/status")).expect("read /proc/<pid>/status");
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("VmRSS:") {
            if let Some(num) = rest.split_whitespace().next() {
                if let Ok(kib) = num.parse::<usize>() {
                    return kib;
                }
            }
        }
    }
    panic!("VmRSS not found in /proc/{pid}/status");
}

fn count_tab_dirs(home: &Path) -> usize {
    let root = home.join(".agents-term").join("agents_tabs");
    let Ok(rd) = fs::read_dir(root) else {
        return 0;
    };
    rd.flatten()
        .filter(|e| e.file_type().is_ok_and(|ft| ft.is_dir()))
        .count()
}

fn count_shell_tmp_dirs(home: &Path) -> usize {
    let root = home.join(".agents-term").join("tmp");
    let Ok(rd) = fs::read_dir(root) else {
        return 0;
    };
    rd.flatten()
        .filter(|e| e.file_name().to_string_lossy().starts_with("shell-"))
        .count()
}

fn snapshot_daemon(pid: u32, home: &Path) -> ProcSnapshot {
    let (live_children, zombie_children, _) = direct_children(pid);
    ProcSnapshot {
        fd_count: open_fd_count(pid),
        live_children,
        zombie_children,
        vm_rss_kib: vm_rss_kib(pid),
        tab_dirs: count_tab_dirs(home),
        shell_tmp_dirs: count_shell_tmp_dirs(home),
    }
}

/// Waits for async child reaping, WS teardown, and the 250ms debounced store persistence flush
/// (which deletes pruned tab folders) to finish before sampling.
fn wait_for_quiesce(
    daemon: &SoakDaemon,
    home: &Path,
    expected_max_fds: Option<usize>,
) -> ProcSnapshot {
    // Wait long enough for StoreInner's 250ms save debounce to flush pending tab-dir deletions.
    thread::sleep(Duration::from_millis(350));

    let pid = daemon.pid();
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let snap = snapshot_daemon(pid, home);
        let children_clean = snap.live_children == 0 && snap.zombie_children == 0;
        let fds_ok = expected_max_fds.is_none_or(|max| snap.fd_count <= max);
        let dirs_ok = snap.tab_dirs <= MAX_CLOSED_TABS && snap.shell_tmp_dirs == 0;
        if children_clean && fds_ok && dirs_ok {
            return snap;
        }
        if Instant::now() >= deadline {
            return snap;
        }
        thread::sleep(Duration::from_millis(50));
    }
}

fn gzip_bytes(data: &[u8]) -> Vec<u8> {
    use std::io::Write;
    let mut enc = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
    enc.write_all(data).unwrap();
    enc.finish().unwrap()
}

fn gunzip_bytes(data: &[u8]) -> Vec<u8> {
    use std::io::Read;
    let mut dec = flate2::read::MultiGzDecoder::new(data);
    let mut out = Vec::new();
    dec.read_to_end(&mut out).unwrap();
    out
}

fn decode_chunked_body(raw: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut idx = 0usize;
    while idx < raw.len() {
        let Some(rel_end) = raw[idx..].windows(2).position(|w| w == b"\r\n") else {
            break;
        };
        let size_line = std::str::from_utf8(&raw[idx..idx + rel_end])
            .unwrap()
            .split(';')
            .next()
            .unwrap()
            .trim();
        let Ok(size) = usize::from_str_radix(size_line, 16) else {
            break;
        };
        idx += rel_end + 2;
        if size == 0 {
            break;
        }
        out.extend_from_slice(&raw[idx..idx + size]);
        idx += size + 2;
    }
    out
}

fn http_gzip_cycle(
    daemon: &SoakDaemon,
    path: &str,
    method: &str,
    json_body: Option<Value>,
) -> Value {
    use std::io::{Read, Write};
    let mut stream = std::net::TcpStream::connect(("127.0.0.1", daemon.port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(10)))
        .unwrap();
    let gz_body = json_body.map(|v| gzip_bytes(&serde_json::to_vec(&v).unwrap()));
    let mut req = format!(
        "{method} {path} HTTP/1.1\r\n\
         Host: 127.0.0.1:{}\r\n\
         Authorization: Bearer {}\r\n\
         Accept-Encoding: gzip\r\n\
         Connection: close\r\n",
        daemon.port, daemon.token
    );
    if let Some(ref b) = gz_body {
        req.push_str("Content-Type: application/json\r\n");
        req.push_str("Content-Encoding: gzip\r\n");
        req.push_str(&format!("Content-Length: {}\r\n", b.len()));
    }
    req.push_str("\r\n");
    stream.write_all(req.as_bytes()).unwrap();
    if let Some(ref b) = gz_body {
        stream.write_all(b).unwrap();
    }
    let mut raw = Vec::new();
    stream.read_to_end(&mut raw).unwrap();
    let split = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .expect("HTTP response head");
    let head = String::from_utf8_lossy(&raw[..split]).to_ascii_lowercase();
    let status: u16 = head
        .lines()
        .next()
        .unwrap()
        .split_whitespace()
        .nth(1)
        .unwrap()
        .parse()
        .unwrap();
    assert_eq!(status, 200, "gzip HTTP {method} {path} failed: {head}");
    let body_raw = if head.contains("transfer-encoding: chunked") {
        decode_chunked_body(&raw[split + 4..])
    } else {
        raw[split + 4..].to_vec()
    };
    let decoded = if head.contains("content-encoding: gzip") {
        gunzip_bytes(&body_raw)
    } else {
        body_raw
    };
    serde_json::from_slice(&decoded).unwrap()
}

/// Runs one mixed batch of 4 concurrent tabs (1 streaming agent tab, 1 mid-stream-deleted or
/// normal agent tab, 1 interactive PTY tab, 1 command-mode persistent shell tab) plus main `/ws`
/// client churn and gzipped HTTP request/response cycles.
fn run_mixed_batch(daemon: &SoakDaemon, work: &Path, batch_idx: usize) {
    let cwd = work.to_string_lossy().into_owned();

    // Exercise gzipped HTTP responses and gzipped request bodies each batch.
    let info = http_gzip_cycle(daemon, "/api/info", "GET", None);
    assert!(info.get("version").is_some());
    if batch_idx.is_multiple_of(4) {
        let dump_resp = http_gzip_cycle(
            daemon,
            "/api/debug/dumps",
            "POST",
            Some(json!({
                "reason": format!("soak-{batch_idx}"),
                "state": { "pad": "s".repeat(1024) }
            })),
        );
        assert_eq!(dump_resp["ok"].as_bool(), Some(true));
    }

    // Main /ws client connects (alternating compressed permessage-deflate and plain),
    // receives snapshot, and stays open during part of the batch so deflate state is soaked too.
    let mut main_ws = connect_ws(
        daemon.port,
        "/ws",
        &daemon.token,
        batch_idx.is_multiple_of(2),
    );
    let snapshot_frame = main_ws.read_frame();
    assert!(
        matches!(snapshot_frame, Some(TestWsFrame::Text(ref s)) if s.contains("\"snapshot\"")),
        "expected /ws snapshot"
    );

    // Create 4 tabs concurrently (within MAX_OPEN_TABS = 10).
    let agent_done_tab = daemon.create_tab(json!({
        "agent": "claude",
        "cwd": cwd,
        "title": format!("AgentDone-{batch_idx}")
    }));
    let interrupt_mid_stream = batch_idx % 2 == 1;
    let agent_second_tab = daemon.create_tab(json!({
        "agent": "claude",
        "cwd": cwd,
        "title": format!("AgentTwo-{batch_idx}")
    }));
    let pty_tab = daemon.create_tab(json!({
        "agent": "shell",
        "shellMode": "pty",
        "cwd": cwd,
        "title": format!("Pty-{batch_idx}")
    }));
    let cmd_shell_tab = daemon.create_tab(json!({
        "agent": "shell",
        "cwd": cwd,
        "title": format!("CmdShell-{batch_idx}")
    }));

    // Kick off agent turns and command-mode shell turn in parallel.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_done_tab}/messages"),
        Some(json!({ "text": format!("hello soak {batch_idx}") })),
    );
    assert_eq!(st, 200);

    let second_prompt = if interrupt_mid_stream {
        format!("STREAM_FOREVER {batch_idx}")
    } else {
        format!("second soak {batch_idx}")
    };
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_second_tab}/messages"),
        Some(json!({ "text": second_prompt })),
    );
    assert_eq!(st, 200);

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{cmd_shell_tab}/messages"),
        Some(json!({ "text": format!("echo CMD_SOAK_{batch_idx}") })),
    );
    assert_eq!(st, 200);

    // Exercise interactive PTY WebSocket: alternate graceful exit+restart vs. abrupt delete with
    // a live background job so both reaping and SIGKILL process-group cleanup are soak-tested.
    let mut pty_ws = connect_ws(
        daemon.port,
        &format!("/api/tabs/{pty_tab}/pty?afterSeq=0&cols=80&rows=24"),
        &daemon.token,
        true,
    );
    drain_pty_until_replay_end(&mut pty_ws);

    if batch_idx.is_multiple_of(2) {
        let marker = format!("PTY_EXIT_{batch_idx}");
        pty_ws.send_binary(format!("echo {marker}; exit 0\n").as_bytes());
        read_pty_until_exit(&mut pty_ws);
        pty_ws.send_close();
        drop(pty_ws);

        // Reconnect with ?restart=1 to verify replacing an exited PtySession leaks nothing.
        let mut pty_ws2 = connect_ws(
            daemon.port,
            &format!("/api/tabs/{pty_tab}/pty?restart=1&cols=80&rows=24"),
            &daemon.token,
            true,
        );
        drain_pty_until_replay_end(&mut pty_ws2);
        let marker2 = format!("PTY_RESTART_{batch_idx}");
        pty_ws2.send_binary(format!("echo {marker2}\n").as_bytes());
        let _ = read_pty_until_contains(&mut pty_ws2, &marker2);
        pty_ws2.send_close();
        drop(pty_ws2);
        daemon.delete_tab(&pty_tab);
    } else {
        let start_tag = format!("PTY_BG_{batch_idx}_PID=");
        let end_tag = format!("_END_{batch_idx}");
        pty_ws.send_binary(
            format!(
                "sleep 60 & printf 'PTY_BG_%d_PID=%s_END_%d\\n' {batch_idx} \"$!\" {batch_idx}\n"
            )
            .as_bytes(),
        );
        let out = read_pty_until_contains(&mut pty_ws, &end_tag);
        let sleep_pid: u32 = out
            .rsplit_once(&start_tag)
            .and_then(|(_, rest)| rest.split_once(&end_tag))
            .and_then(|(digits, _)| digits.trim().parse::<u32>().ok())
            .unwrap_or_else(|| panic!("failed to parse sleep pid from PTY output: {out:?}"));
        // Delete while the WebSocket and background job are still active.
        daemon.delete_tab(&pty_tab);
        drop(pty_ws);
        wait_pid_exited(sleep_pid);
    }

    // Periodically exercise attachment uploads + HTML artifact creation/caching on agent tabs.
    if batch_idx.is_multiple_of(4) {
        daemon.upload_tiny_png(&agent_done_tab);
        let (st, resp) = daemon.api(
            "POST",
            &format!("/api/tabs/{agent_done_tab}/artifacts"),
            Some(json!({
                "html": format!("<html><head><title>Soak {batch_idx}</title></head><body>ok</body></html>")
            })),
        );
        assert_eq!(st, 200, "create artifact failed: {resp}");
    }

    // Settle or mid-stream-delete the remaining tabs.
    if interrupt_mid_stream {
        daemon.wait_streaming_started(&agent_second_tab);
        daemon.delete_tab(&agent_second_tab);
    } else {
        daemon.wait_settled(&agent_second_tab, 2);
        daemon.delete_tab(&agent_second_tab);
    }

    daemon.wait_settled(&agent_done_tab, 2);
    daemon.delete_tab(&agent_done_tab);

    daemon.wait_settled(&cmd_shell_tab, 2);
    daemon.delete_tab(&cmd_shell_tab);

    // Periodically exercise closed-tab revive + re-delete lifecycle.
    if batch_idx.is_multiple_of(4) {
        let (st, revived) = daemon.api(
            "POST",
            &format!("/api/tabs/closed/{cmd_shell_tab}/revive"),
            Some(json!({})),
        );
        assert_eq!(st, 200, "revive_tab({cmd_shell_tab}) failed: {revived}");
        daemon.delete_tab(&cmd_shell_tab);
    }

    // Alternate clean WS Close frames and abrupt TCP drops to exercise server socket cleanup.
    if batch_idx.is_multiple_of(2) {
        main_ws.send_close();
    }
    drop(main_ws);
}

#[test]
fn daemon_resource_leak_soak_tabs_ptys_fds_zombies_and_memory() {
    let home = make_temp_dir("agentsterm-soak");
    let work = home.join("work");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&work).unwrap();
    write_fake_claude(&fake_bin);

    let daemon = SoakDaemon::start(&home, &fake_bin);
    let pid = daemon.pid();

    // Warmup beyond MAX_CLOSED_TABS so closed-tab retention and allocator arenas plateau.
    for batch_idx in 0..WARMUP_BATCHES {
        run_mixed_batch(&daemon, &work, batch_idx);
    }
    let baseline = wait_for_quiesce(&daemon, &home, None);
    let (_, _, baseline_child_details) = direct_children(pid);
    assert_eq!(
        baseline.live_children, 0,
        "unexpected live children after warmup: {baseline_child_details:?}"
    );
    assert_eq!(
        baseline.zombie_children, 0,
        "unexpected zombie children after warmup: {baseline_child_details:?}"
    );
    assert!(
        baseline.tab_dirs <= MAX_CLOSED_TABS,
        "warmup tab dirs exceeded cap: {}",
        baseline.tab_dirs
    );
    assert_eq!(
        baseline.shell_tmp_dirs, 0,
        "warmup leaked persistent shell tmp dirs: {}",
        baseline.shell_tmp_dirs
    );

    let soak_start = Instant::now();
    for offset in 0..SOAK_BATCHES {
        run_mixed_batch(&daemon, &work, WARMUP_BATCHES + offset);
    }
    let soak_elapsed = soak_start.elapsed();

    let after = wait_for_quiesce(&daemon, &home, Some(baseline.fd_count + MAX_FD_DRIFT));
    let (_, _, after_child_details) = direct_children(pid);
    let rss_growth_kib = after.vm_rss_kib.saturating_sub(baseline.vm_rss_kib);

    println!(
        "daemon soak ({} warmup + {} soak tabs in {:.2}s): \
         fds {} -> {}, children {} -> {}, zombies {} -> {}, \
         VmRSS {} KiB -> {} KiB (delta +{} KiB), tab_dirs {} -> {}, shell_tmp_dirs {} -> {}",
        WARMUP_BATCHES * 4,
        SOAK_BATCHES * 4,
        soak_elapsed.as_secs_f64(),
        baseline.fd_count,
        after.fd_count,
        baseline.live_children,
        after.live_children,
        baseline.zombie_children,
        after.zombie_children,
        baseline.vm_rss_kib,
        after.vm_rss_kib,
        rss_growth_kib,
        baseline.tab_dirs,
        after.tab_dirs,
        baseline.shell_tmp_dirs,
        after.shell_tmp_dirs,
    );

    assert_eq!(
        after.live_children, 0,
        "leaked live child processes after soak: {after_child_details:?}"
    );
    assert_eq!(
        after.zombie_children, 0,
        "leaked zombie child processes after soak: {after_child_details:?}"
    );
    assert!(
        after.fd_count <= baseline.fd_count + MAX_FD_DRIFT,
        "file descriptor leak detected: baseline={}, after={} (max allowed {}); open fds: {:?}",
        baseline.fd_count,
        after.fd_count,
        baseline.fd_count + MAX_FD_DRIFT,
        describe_open_fds(pid),
    );
    assert!(
        rss_growth_kib <= MAX_RSS_GROWTH_KIB,
        "VmRSS grew by {rss_growth_kib} KiB (baseline={} KiB, after={} KiB, limit={MAX_RSS_GROWTH_KIB} KiB)",
        baseline.vm_rss_kib,
        after.vm_rss_kib,
    );
    assert!(
        after.tab_dirs <= MAX_CLOSED_TABS,
        "on-disk tab dirs exceeded MAX_CLOSED_TABS ({MAX_CLOSED_TABS}): {}",
        after.tab_dirs
    );
    assert_eq!(
        after.shell_tmp_dirs, 0,
        "leaked persistent shell tmp dirs after soak: {}",
        after.shell_tmp_dirs
    );

    // Confirm the daemon still answers requests cleanly and tab state is bounded after the soak.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200, "daemon unhealthy after soak: {info}");
    let (st, tabs) = daemon.api("GET", "/api/tabs", None);
    assert_eq!(st, 200, "list tabs failed after soak: {tabs}");
    assert_eq!(tabs["tabs"].as_array().unwrap().len(), 0);
    assert!(
        tabs["closedTabs"].as_array().unwrap().len() <= MAX_CLOSED_TABS,
        "closedTabs exceeded cap: {}",
        tabs["closedTabs"].as_array().unwrap().len()
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
