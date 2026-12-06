use crate::common;
use serde_json::{json, Value};
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

pub(crate) fn bin_path() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_agentsterm-daemon"))
}

pub(crate) fn free_port() -> u16 {
    TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port()
}

pub(crate) fn make_temp_dir(prefix: &str) -> PathBuf {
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

/// Exits a fake `claude` or `codex` when the daemon asks it for its models
/// (`claude -p --input-format ...` or `codex app-server ...`), so tests that log every launch
/// only see turns. The daemon then uses the models from local files.
pub(crate) const MODEL_QUERY_EXIT: &str =
    "case \"${1:-} ${2:-}\" in \"-p --input-format\"|\"app-server --stdio\") exit 0 ;; esac\n";

/// Writes an executable script. Fake `claude` and `codex` CLIs ignore model queries (see
/// [`MODEL_QUERY_EXIT`]).
pub(crate) fn write_exec(path: &Path, body: &str) {
    let is_agent_cli = matches!(
        path.file_name().and_then(|n| n.to_str()),
        Some("claude" | "codex")
    );
    let body = match body.split_once('\n') {
        Some((shebang, rest)) if is_agent_cli && shebang.starts_with("#!") => {
            format!("{shebang}\n{MODEL_QUERY_EXIT}{rest}")
        }
        _ => body.to_string(),
    };
    fs::write(path, body).unwrap();
    fs::set_permissions(path, fs::Permissions::from_mode(0o755)).unwrap();
}

pub(crate) fn seed_split_workspace(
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

pub(crate) struct TestDaemon {
    pub(crate) child: Child,
    pub(crate) port: u16,
    pub(crate) token: String,
}

impl TestDaemon {
    pub(crate) fn start(home: &Path, extra_bin: Option<&Path>) -> Self {
        Self::start_with_app_home(home, None, extra_bin)
    }

    pub(crate) fn start_with_app_home(
        home: &Path,
        app_home_override: Option<&Path>,
        extra_bin: Option<&Path>,
    ) -> Self {
        let trace_args = common::trace_args();
        let trace_args: Vec<&str> = trace_args.iter().filter_map(|a| a.to_str()).collect();
        Self::spawn_with_path(home, app_home_override, extra_bin, false, &trace_args)
    }

    pub(crate) fn start_with_isolated_path(home: &Path, isolated_bin: &Path) -> Self {
        let trace_args = common::trace_args();
        let trace_args: Vec<&str> = trace_args.iter().filter_map(|a| a.to_str()).collect();
        Self::spawn_with_path(home, None, Some(isolated_bin), true, &trace_args)
    }

    /// Starts a daemon with exactly `extra_args` after the usual `serve` arguments.
    pub(crate) fn spawn(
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

    pub(crate) fn api(&self, method: &str, path: &str, body: Option<Value>) -> (u16, Value) {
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
    pub(crate) fn api_raw(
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

    pub(crate) fn upload_image(&self, tab_id: &str, bytes: &[u8]) -> (u16, Value) {
        let (status, _, body) = self.api_raw(
            "POST",
            &format!("/api/tabs/{tab_id}/attachments"),
            Some(&self.token),
            Some(bytes),
        );
        (status, serde_json::from_slice(&body).unwrap_or(Value::Null))
    }

    pub(crate) fn create_tab(&self, agent: &str, cwd: &Path) -> String {
        let (st, created) = self.api(
            "POST",
            "/api/tabs",
            Some(json!({ "agent": agent, "cwd": cwd.to_string_lossy() })),
        );
        assert_eq!(st, 200, "{created}");
        created["tab"]["id"].as_str().unwrap().to_string()
    }

    pub(crate) fn wait_settled(&self, tab_id: &str, expected_msg_count: usize) -> Value {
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

    pub(crate) fn kill_sigkill(&mut self) {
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

/// A minimal valid-looking PNG: the signature followed by filler bytes.
pub(crate) fn fake_png(fill: u8, len: usize) -> Vec<u8> {
    let mut bytes = b"\x89PNG\r\n\x1a\n".to_vec();
    bytes.resize(len.max(bytes.len()), fill);
    bytes
}

/// A fake `claude` that records its arguments and answers with one line of text. A prompt
/// containing `SLOW_TURN` keeps the turn running long enough to queue messages behind it.
pub(crate) fn write_fake_claude(fake_bin: &Path, args_log: &Path) {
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

pub(crate) struct TestWsClient {
    pub(crate) stream: TcpStream,
    negotiated_extensions: Option<String>,
    inflate: Option<flate2::Decompress>,
}

pub(crate) struct TestWsFrameMeta {
    pub(crate) frame: TestWsFrame,
    pub(crate) wire_len: usize,
    pub(crate) compressed: bool,
    pub(crate) close_code: Option<u16>,
}

pub(crate) enum TestWsFrame {
    Text(String),
    Binary(Vec<u8>),
    Close,
}

pub(crate) fn raw_deflate_message(input: &[u8]) -> Vec<u8> {
    let mut comp = flate2::Compress::new(flate2::Compression::fast(), false);
    let mut out = Vec::with_capacity(input.len() / 2 + 64);
    let mut offset = 0usize;
    let mut chunk = [0u8; 4096];
    while offset < input.len() {
        let before_in = comp.total_in() as usize;
        let before_out = comp.total_out() as usize;
        comp.compress(&input[offset..], &mut chunk, flate2::FlushCompress::None)
            .expect("deflate compress");
        offset += comp.total_in() as usize - before_in;
        out.extend_from_slice(&chunk[..(comp.total_out() as usize - before_out)]);
    }
    loop {
        let before_out = comp.total_out() as usize;
        let status = comp
            .compress(&[], &mut chunk, flate2::FlushCompress::Sync)
            .expect("deflate sync flush");
        let produced = comp.total_out() as usize - before_out;
        out.extend_from_slice(&chunk[..produced]);
        if produced == 0 && status == flate2::Status::Ok {
            break;
        }
        if out.ends_with(&[0x00, 0x00, 0xff, 0xff]) && produced < chunk.len() {
            break;
        }
    }
    if out.ends_with(&[0x00, 0x00, 0xff, 0xff]) {
        out.truncate(out.len() - 4);
    }
    out
}

impl TestWsClient {
    pub(crate) fn connect(
        port: u16,
        path_and_query: &str,
        token: Option<&str>,
    ) -> Result<Self, u16> {
        Self::connect_with_headers(port, path_and_query, token, &[])
    }

    pub(crate) fn connect_with_deflate(
        port: u16,
        path_and_query: &str,
        token: Option<&str>,
    ) -> Result<Self, u16> {
        Self::connect_with_headers(
            port,
            path_and_query,
            token,
            &[("Sec-WebSocket-Extensions", "permessage-deflate")],
        )
    }

    pub(crate) fn negotiated_extensions(&self) -> Option<&str> {
        self.negotiated_extensions.as_deref()
    }

    pub(crate) fn connect_with_headers(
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
        let negotiated_extensions = header_str.lines().skip(1).find_map(|line| {
            let (name, value) = line.split_once(':')?;
            if name.trim().eq_ignore_ascii_case("sec-websocket-extensions") {
                Some(value.trim().to_string())
            } else {
                None
            }
        });
        let inflate = negotiated_extensions
            .as_deref()
            .filter(|ext| ext.contains("permessage-deflate"))
            .map(|_| flate2::Decompress::new(false));
        Ok(Self {
            stream,
            negotiated_extensions,
            inflate,
        })
    }

    pub(crate) fn send_raw_frame(&mut self, first_byte: u8, payload: &[u8]) {
        let mask = [0x12u8, 0x34, 0x56, 0x78];
        let mut out = Vec::with_capacity(14 + payload.len());
        out.push(first_byte);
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

    pub(crate) fn send_frame(&mut self, opcode: u8, payload: &[u8]) {
        self.send_raw_frame(0x80 | opcode, payload);
    }

    pub(crate) fn send_compressed_text(&mut self, text: &str) {
        let compressed = raw_deflate_message(text.as_bytes());
        // FIN (0x80) | RSV1 (0x40) | OpCode::Text (0x1)
        self.send_raw_frame(0xC1, &compressed);
    }

    pub(crate) fn send_text(&mut self, text: &str) {
        self.send_frame(0x1, text.as_bytes());
    }

    pub(crate) fn subscribe_tab(
        &mut self,
        tab_id: &str,
        sync_id: u64,
        stream_epoch: Option<&str>,
        after_seq: Option<u64>,
    ) -> Value {
        let mut payload = serde_json::json!({
            "type": "tab_subscribe",
            "tabId": tab_id,
            "syncId": sync_id,
        });
        if let Some(ep) = stream_epoch {
            payload["streamEpoch"] = serde_json::json!(ep);
        }
        if let Some(seq) = after_seq {
            payload["afterSeq"] = serde_json::json!(seq);
        }
        self.send_text(&payload.to_string());
        read_ws_event_of_type(self, "tab_sync")
    }

    pub(crate) fn unsubscribe_tab(&mut self, tab_id: Option<&str>) {
        let payload = match tab_id {
            Some(id) => serde_json::json!({ "type": "tab_unsubscribe", "tabId": id }),
            None => serde_json::json!({ "type": "tab_unsubscribe" }),
        };
        self.send_text(&payload.to_string());
    }

    pub(crate) fn send_binary(&mut self, data: &[u8]) {
        self.send_frame(0x2, data);
    }

    pub(crate) fn read_frame(&mut self) -> Option<TestWsFrame> {
        self.read_frame_with_meta().map(|meta| meta.frame)
    }

    pub(crate) fn read_frame_with_meta(&mut self) -> Option<TestWsFrameMeta> {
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
            let wire_len = payload.len();
            if rsv1 && (opcode == 0x1 || opcode == 0x2) {
                let inflate = self
                    .inflate
                    .as_mut()
                    .expect("received RSV1 compressed frame without negotiated permessage-deflate");
                payload.extend_from_slice(&[0x00, 0x00, 0xff, 0xff]);
                let mut inflated = Vec::with_capacity(wire_len * 4 + 64);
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
                        .expect("inflate permessage-deflate frame");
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
                    return Some(TestWsFrameMeta {
                        frame: TestWsFrame::Text(String::from_utf8_lossy(&payload).into_owned()),
                        wire_len,
                        compressed: rsv1,
                        close_code: None,
                    });
                }
                0x2 => {
                    return Some(TestWsFrameMeta {
                        frame: TestWsFrame::Binary(payload),
                        wire_len,
                        compressed: rsv1,
                        close_code: None,
                    });
                }
                0x8 => {
                    let close_code = if payload.len() >= 2 {
                        Some(u16::from_be_bytes([payload[0], payload[1]]))
                    } else {
                        None
                    };
                    return Some(TestWsFrameMeta {
                        frame: TestWsFrame::Close,
                        wire_len,
                        compressed: false,
                        close_code,
                    });
                }
                0x9 => self.send_frame(0xA, &payload),
                _ => continue,
            }
        }
    }
}

pub(crate) fn read_pty_until_contains(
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

pub(crate) fn read_ws_event_of_type(ws: &mut TestWsClient, wanted: &str) -> Value {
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

pub(crate) fn wait_for_tab_idle(daemon: &TestDaemon, tab_id: &str, timeout: Duration) -> Value {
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

pub(crate) fn send_http_with_headers(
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
