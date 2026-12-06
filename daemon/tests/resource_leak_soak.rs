#![cfg(target_os = "linux")]

mod common;

use serde_json::{json, Value};
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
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

struct SoakDaemon {
    child: Child,
    port: u16,
    token: String,
}

impl SoakDaemon {
    /// Starts the daemon without `--trace-dir` so CI's Perfetto trace buffer does not inflate
    /// `VmRSS` during the soak.
    fn start(home: &Path, extra_bin: &Path) -> Self {
        common::stub_gh(home);
        let port = free_port();
        let cur_path = std::env::var("PATH").unwrap_or_default();
        let mut cmd = Command::new(bin_path());
        cmd.args(["serve", "--host", "127.0.0.1", "--port", &port.to_string()])
            .env("HOME", home)
            .env_remove("AGENTSTERM_HOME")
            .env("PATH", format!("{}:{cur_path}", extra_bin.display()))
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        let mut child = cmd.spawn().expect("spawn soak daemon");
        let stdout = child.stdout.take().unwrap();
        let stderr = child.stderr.take().unwrap();
        let mut reader = BufReader::new(stdout);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        assert!(
            line.contains("listening on http://127.0.0.1"),
            "Unexpected startup line: {line}"
        );

        let cfg_path = home.join(".agents-term").join("config.json");
        let cfg: Value = serde_json::from_str(&fs::read_to_string(cfg_path).unwrap()).unwrap();
        let token = cfg["token"].as_str().unwrap().to_string();

        // Drain stdout and stderr in the background so pipes never block the daemon.
        thread::spawn(move || {
            let mut sink = Vec::new();
            let _ = reader.read_to_end(&mut sink);
        });
        thread::spawn(move || {
            let mut err_reader = stderr;
            let mut sink = Vec::new();
            let _ = err_reader.read_to_end(&mut sink);
        });

        Self { child, port, token }
    }

    fn pid(&self) -> u32 {
        self.child.id()
    }

    fn api(&self, method: &str, path: &str, body: Option<Value>) -> (u16, Value) {
        let mut stream = TcpStream::connect(("127.0.0.1", self.port)).unwrap();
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

    fn create_tab(&self, body: Value) -> String {
        let (st, resp) = self.api("POST", "/api/tabs", Some(body));
        assert_eq!(st, 200, "create_tab failed: {resp}");
        resp["tab"]["id"].as_str().unwrap().to_string()
    }

    fn upload_tiny_png(&self, tab_id: &str) {
        let mut stream = TcpStream::connect(("127.0.0.1", self.port)).unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(15)))
            .unwrap();
        let png: &[u8] = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR";
        let req = format!(
            "POST /api/tabs/{tab_id}/attachments HTTP/1.1\r\n\
             Host: 127.0.0.1:{}\r\n\
             Authorization: Bearer {}\r\n\
             Content-Type: application/octet-stream\r\n\
             Content-Length: {}\r\n\
             Connection: close\r\n\r\n",
            self.port,
            self.token,
            png.len()
        );
        stream.write_all(req.as_bytes()).unwrap();
        stream.write_all(png).unwrap();
        let mut raw = String::new();
        stream.read_to_string(&mut raw).unwrap();
        let status: u16 = raw
            .lines()
            .next()
            .unwrap_or("")
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        assert_eq!(status, 200, "upload_tiny_png({tab_id}) failed: {raw}");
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

impl Drop for SoakDaemon {
    fn drop(&mut self) {
        unsafe {
            let _ = libc::kill(self.child.id() as libc::pid_t, libc::SIGTERM);
        }
        let deadline = Instant::now() + Duration::from_secs(3);
        while Instant::now() < deadline {
            if let Ok(Some(_)) = self.child.try_wait() {
                return;
            }
            thread::sleep(Duration::from_millis(25));
        }
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

struct WsClient {
    stream: TcpStream,
    inflate: Option<flate2::Decompress>,
}

enum WsFrame {
    Text(String),
    Binary(Vec<u8>),
    Close,
}

impl WsClient {
    fn connect(port: u16, path_and_query: &str, token: &str) -> Self {
        Self::connect_with_deflate(port, path_and_query, token, false)
    }

    fn connect_with_deflate(
        port: u16,
        path_and_query: &str,
        token: &str,
        enable_deflate: bool,
    ) -> Self {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).expect("connect ws");
        stream
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        let ext_header = if enable_deflate {
            "Sec-WebSocket-Extensions: permessage-deflate\r\n"
        } else {
            ""
        };
        let req = format!(
            "GET {path_and_query} HTTP/1.1\r\n\
             Host: 127.0.0.1:{port}\r\n\
             Upgrade: websocket\r\n\
             Connection: Upgrade\r\n\
             Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\
             Sec-WebSocket-Version: 13\r\n\
             {ext_header}\
             Authorization: Bearer {token}\r\n\r\n"
        );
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
        assert_eq!(
            status, 101,
            "WS upgrade failed for {path_and_query}: {header_str}"
        );
        let negotiated = header_str.lines().any(|l| {
            l.to_ascii_lowercase()
                .starts_with("sec-websocket-extensions:")
                && l.contains("permessage-deflate")
        });
        if enable_deflate {
            assert!(
                negotiated,
                "expected permessage-deflate negotiation for {path_and_query}: {header_str}"
            );
        }
        let inflate = negotiated.then(|| flate2::Decompress::new(false));
        Self { stream, inflate }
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

    fn send_binary(&mut self, data: &[u8]) {
        self.send_frame(0x2, data);
    }

    fn send_close(&mut self) {
        let _ = self.stream.write_all(&[0x88, 0x80, 0x12, 0x34, 0x56, 0x78]);
        let _ = self.stream.flush();
    }

    fn read_frame(&mut self) -> Option<WsFrame> {
        loop {
            let mut hdr = [0u8; 2];
            if self.stream.read_exact(&mut hdr).is_err() {
                return None;
            }
            let rsv1 = (hdr[0] & 0x40) != 0;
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
            if rsv1 && (opcode == 0x1 || opcode == 0x2) {
                let inflate = self.inflate.as_mut().expect("permessage-deflate inflater");
                payload.extend_from_slice(&[0x00, 0x00, 0xff, 0xff]);
                let mut inflated = Vec::with_capacity(payload.len() * 4 + 64);
                let mut offset = 0usize;
                let mut chunk = [0u8; 8192];
                while offset < payload.len() {
                    let before_in = inflate.total_in() as usize;
                    let before_out = inflate.total_out() as usize;
                    inflate
                        .decompress(
                            &payload[offset..],
                            &mut chunk,
                            flate2::FlushDecompress::Sync,
                        )
                        .expect("inflate ws frame");
                    let consumed = inflate.total_in() as usize - before_in;
                    let produced = inflate.total_out() as usize - before_out;
                    offset += consumed;
                    inflated.extend_from_slice(&chunk[..produced]);
                    if consumed == 0 && produced == 0 {
                        break;
                    }
                }
                payload = inflated;
            }
            match opcode {
                0x1 => {
                    return Some(WsFrame::Text(
                        String::from_utf8_lossy(&payload).into_owned(),
                    ))
                }
                0x2 => return Some(WsFrame::Binary(payload)),
                0x8 => return Some(WsFrame::Close),
                0x9 => self.send_frame(0xA, &payload),
                _ => continue,
            }
        }
    }
}

fn drain_pty_until_replay_end(ws: &mut WsClient) {
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        match ws.read_frame() {
            Some(WsFrame::Text(s)) => {
                if s.contains("\"replay_end\"") {
                    return;
                }
            }
            Some(WsFrame::Binary(_)) => {}
            other => panic!(
                "unexpected PTY frame before replay_end: {}",
                matches!(other, Some(WsFrame::Close))
            ),
        }
    }
    panic!("timed out waiting for PTY replay_end");
}

fn read_pty_until_contains(ws: &mut WsClient, needle: &str) -> String {
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut text = String::new();
    while Instant::now() < deadline {
        if let Some(WsFrame::Binary(frame)) = ws.read_frame() {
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

fn read_pty_until_exit(ws: &mut WsClient) {
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        match ws.read_frame() {
            Some(WsFrame::Text(s)) if s.contains("\"type\":\"exit\"") => return,
            Some(WsFrame::Binary(_)) | Some(WsFrame::Text(_)) => {}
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

/// Runs one mixed batch of 4 concurrent tabs (1 streaming agent tab, 1 mid-stream-deleted or
/// normal agent tab, 1 interactive PTY tab, 1 command-mode persistent shell tab) plus main `/ws`
/// client churn.
fn run_mixed_batch(daemon: &SoakDaemon, work: &Path, batch_idx: usize) {
    let cwd = work.to_string_lossy().into_owned();

    // Main /ws client connects (alternating compressed permessage-deflate and plain),
    // receives snapshot, and stays open during part of the batch so deflate state is soaked too.
    let mut main_ws = WsClient::connect_with_deflate(
        daemon.port,
        "/ws",
        &daemon.token,
        batch_idx.is_multiple_of(2),
    );
    let snapshot_frame = main_ws.read_frame();
    assert!(
        matches!(snapshot_frame, Some(WsFrame::Text(ref s)) if s.contains("\"snapshot\"")),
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
    let mut pty_ws = WsClient::connect(
        daemon.port,
        &format!("/api/tabs/{pty_tab}/pty?afterSeq=0&cols=80&rows=24"),
        &daemon.token,
    );
    drain_pty_until_replay_end(&mut pty_ws);

    if batch_idx.is_multiple_of(2) {
        let marker = format!("PTY_EXIT_{batch_idx}");
        pty_ws.send_binary(format!("echo {marker}; exit 0\n").as_bytes());
        read_pty_until_exit(&mut pty_ws);
        pty_ws.send_close();
        drop(pty_ws);

        // Reconnect with ?restart=1 to verify replacing an exited PtySession leaks nothing.
        let mut pty_ws2 = WsClient::connect(
            daemon.port,
            &format!("/api/tabs/{pty_tab}/pty?restart=1&cols=80&rows=24"),
            &daemon.token,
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
