#![allow(clippy::too_many_lines)]

mod common;

use base64::Engine;
use common::http::json_request_try as http_call;
use common::{bin_path as real_bin_path, bind_unique_listener, free_port, make_temp_dir};
use ed25519_dalek::{Signer, SigningKey};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Write};
use std::net::TcpStream;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

fn asset_name() -> &'static str {
    match std::env::consts::ARCH {
        "x86_64" => "agentsterm-daemon-linux-x86_64",
        "aarch64" => "agentsterm-daemon-linux-aarch64",
        other => panic!("unsupported test arch: {other}"),
    }
}

fn spawn_lock() -> &'static Mutex<()> {
    static LOCK: OnceLock<Mutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| Mutex::new(()))
}

fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

const TEST_SIGNING_DOMAIN_PREFIX: &[u8] = b"agentsterm-release-sha256-v1\n";
const TEST_ED25519_SPKI_PREFIX: [u8; 12] = [
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
];

fn test_signing_key() -> SigningKey {
    SigningKey::from_bytes(&[0x42u8; 32])
}

fn test_signing_pubkey_spki_b64() -> String {
    let key = test_signing_key().verifying_key();
    let mut spki = Vec::with_capacity(44);
    spki.extend_from_slice(&TEST_ED25519_SPKI_PREFIX);
    spki.extend_from_slice(key.as_bytes());
    base64::engine::general_purpose::STANDARD.encode(&spki)
}

fn sign_sha256_body(sha256_body: &str, key: &SigningKey) -> String {
    let mut payload = Vec::with_capacity(TEST_SIGNING_DOMAIN_PREFIX.len() + sha256_body.len());
    payload.extend_from_slice(TEST_SIGNING_DOMAIN_PREFIX);
    payload.extend_from_slice(sha256_body.as_bytes());
    let sig = key.sign(&payload);
    format!(
        "{}\n",
        base64::engine::general_purpose::STANDARD.encode(sig.to_bytes())
    )
}

fn make_wrapper_bytes(real_bin: &Path, hash: &str) -> Vec<u8> {
    format!(
        "#!/bin/sh\n\
         # AGENTSTERM_BUILD_HASH_V1:{hash}:END\n\
         if [ \"$1\" = \"version\" ] && [ \"$2\" = \"--hash-only\" ]; then\n\
           echo \"{hash}\"\n\
           exit 0\n\
         fi\n\
         if [ \"$1\" = \"version\" ]; then\n\
           echo \"0.3.0 {hash}\"\n\
           exit 0\n\
         fi\n\
         export AGENTSTERM_DAEMON_COMMIT=\"{hash}\"\n\
         exec \"{}\" \"$@\"\n",
        real_bin.display()
    )
    .into_bytes()
}

fn make_broken_serve_bytes(hash: &str) -> Vec<u8> {
    format!(
        "#!/bin/sh\n\
         # AGENTSTERM_BUILD_HASH_V1:{hash}:END\n\
         if [ \"$1\" = \"version\" ] && [ \"$2\" = \"--hash-only\" ]; then\n\
           echo \"{hash}\"\n\
           exit 0\n\
         fi\n\
         if [ \"$1\" = \"version\" ]; then\n\
           echo \"0.3.0 {hash}\"\n\
           exit 0\n\
         fi\n\
         echo \"simulated broken daemon startup\" >&2\n\
         exit 42\n"
    )
    .into_bytes()
}

fn spawn_retry_etxtbsy(cmd: &mut Command) -> Child {
    let _guard = spawn_lock().lock().unwrap();
    for attempt in 0..8 {
        match cmd.spawn() {
            Ok(child) => return child,
            Err(e) if e.raw_os_error() == Some(libc::ETXTBSY) && attempt < 7 => {
                thread::sleep(Duration::from_millis(25 * (attempt as u64 + 1)));
            }
            Err(e) => panic!("spawn failed: {e}"),
        }
    }
    cmd.spawn().expect("spawn failed")
}

fn output_retry_etxtbsy(cmd: &mut Command) -> std::process::Output {
    for attempt in 0..8 {
        let res = {
            let _guard = spawn_lock().lock().unwrap();
            cmd.stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::piped())
                .spawn()
        };
        match res {
            Ok(child) => return child.wait_with_output().expect("wait_with_output failed"),
            Err(e) if e.raw_os_error() == Some(libc::ETXTBSY) && attempt < 7 => {
                thread::sleep(Duration::from_millis(25 * (attempt as u64 + 1)));
            }
            Err(e) => panic!("command output failed: {e}"),
        }
    }
    cmd.output().expect("command output failed")
}

fn write_exec_bytes(path: &Path, bytes: &[u8]) {
    let _guard = spawn_lock().lock().unwrap();
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).unwrap();
    }
    let tmp = path.with_file_name(format!(
        ".{}.tmp.{}",
        path.file_name().and_then(|n| n.to_str()).unwrap_or("bin"),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    fs::write(&tmp, bytes).unwrap();
    fs::set_permissions(&tmp, fs::Permissions::from_mode(0o755)).unwrap();
    fs::rename(&tmp, path).unwrap();
}

fn read_pid_from_file(path: &Path) -> Option<i32> {
    fs::read_to_string(path)
        .ok()?
        .lines()
        .next()?
        .trim()
        .parse::<i32>()
        .ok()
        .filter(|&p| p > 1)
}

struct IsolatedEnv {
    root: PathBuf,
    app_home: PathBuf,
    child: Option<Child>,
}

impl IsolatedEnv {
    fn new(prefix: &str) -> Self {
        let root = make_temp_dir(prefix).into_path();
        common::stub_host_clis(&root, None);
        let app_home = root.join("agents-term-home");
        fs::create_dir_all(app_home.join("bin")).unwrap();
        Self {
            root,
            app_home,
            child: None,
        }
    }

    /// Installs a fake `claude` CLI under `$HOME/.local/bin/claude` for testing persisted turns
    /// and busy-turn deferral across daemon self-updates.
    ///
    /// Prompts containing `GATE:<started>:<release>:<reply>` touch `<started>`, wait until
    /// `<release>` exists, then emit `<reply>`. Prompts containing `SLEEP:<started>` touch
    /// `<started>` and sleep 30s. All other prompts reply immediately with `SURVIVED_EXECV`.
    fn install_fake_claude(&self) {
        let bin = self.root.join(".local/bin/claude");
        let script = r#"#!/usr/bin/env sh
case "${1:-} ${2:-}" in
  "-p --input-format"|"app-server --stdio") exit 0 ;;
esac
args="$*"
case "$args" in
  *GATE:*)
    spec="${args#*GATE:}"
    spec="${spec%% *}"
    spec="${spec%%
*}"
    IFS=':' read -r started gate reply <<EOF
$spec
EOF
    touch "$started"
    while [ ! -f "$gate" ]; do sleep 0.1; done
    printf '{"type":"stream_event","session_id":"sess-su","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"%s"}}}\n' "$reply"
    ;;
  *SLEEP:*)
    started="${args#*SLEEP:}"
    started="${started%% *}"
    started="${started%%
*}"
    touch "$started"
    sleep 30
    ;;
  *)
    printf '{"type":"stream_event","session_id":"sess-su","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"SURVIVED_EXECV"}}}\n'
    ;;
esac
"#;
        write_exec_bytes(&bin, script.as_bytes());
    }

    fn installed_bin(&self) -> PathBuf {
        self.app_home.join("bin/agentsterm-daemon")
    }

    fn prev_bin(&self) -> PathBuf {
        self.app_home.join("bin/agentsterm-daemon.prev")
    }

    fn staged_bin(&self) -> PathBuf {
        self.app_home.join("bin/.agentsterm-daemon.staged")
    }

    fn token(&self) -> String {
        let raw = fs::read_to_string(self.app_home.join("config.json")).unwrap();
        let cfg: Value = serde_json::from_str(&raw).unwrap();
        cfg["token"].as_str().unwrap().to_string()
    }

    fn lock_pid(&self) -> Option<i32> {
        read_pid_from_file(&self.app_home.join("daemon.lock"))
    }
}

impl Drop for IsolatedEnv {
    fn drop(&mut self) {
        if let Some(ref mut child) = self.child {
            let _ = child.kill();
            let _ = child.wait();
        }
        let my_pid = std::process::id() as i32;
        let mut killed_pids = Vec::new();
        for pid_file in [
            self.app_home.join("daemon.lock"),
            self.app_home.join("daemon.pid"),
        ] {
            if let Some(pid) = read_pid_from_file(&pid_file) {
                if pid != my_pid {
                    unsafe {
                        let _ = libc::kill(pid, libc::SIGKILL);
                    }
                    killed_pids.push(pid);
                }
            }
        }
        // Also kill any detached process (e.g. `rollback-watch` or a re-exec'd daemon)
        // still running with `AGENTSTERM_HOME=<self.app_home>` so it cannot write
        // `update-last-error.json` back into `self.root` seconds after cleanup.
        for pid in live_pids_for_home(&self.app_home) {
            if pid != my_pid && !killed_pids.contains(&pid) {
                unsafe {
                    let _ = libc::kill(pid, libc::SIGKILL);
                }
                killed_pids.push(pid);
            }
        }
        // Wait briefly for SIGKILLed processes (e.g. re-exec'd daemon or rollback watchdog)
        // to exit so they cannot race with `remove_dir_all` and recreate files under `root`.
        let deadline = Instant::now() + Duration::from_secs(2);
        while !killed_pids.is_empty() && Instant::now() < deadline {
            killed_pids.retain(|&pid| unsafe {
                let reaped = libc::waitpid(pid, std::ptr::null_mut(), libc::WNOHANG);
                if reaped == pid {
                    return false;
                }
                libc::kill(pid, 0) == 0
            });
            if !killed_pids.is_empty() {
                thread::sleep(Duration::from_millis(10));
            }
        }
        for _ in 0..5 {
            if fs::remove_dir_all(&self.root).is_ok() || !self.root.exists() {
                break;
            }
            thread::sleep(Duration::from_millis(20));
        }
    }
}

struct MockArtifact {
    binary_bytes: Vec<u8>,
    sha256_body: String,
    sig_body: Option<String>,
    /// When set, the server advertises the full `Content-Length` for the binary asset
    /// but closes the socket after writing only `truncate_binary_at` bytes.
    truncate_binary_at: Option<usize>,
}

struct MockReleaseServer {
    port: u16,
    artifact: Arc<Mutex<MockArtifact>>,
    stop: Arc<AtomicBool>,
    handle: Option<thread::JoinHandle<()>>,
}

impl MockReleaseServer {
    fn start(binary_bytes: Vec<u8>) -> Self {
        let sha = sha256_hex(&binary_bytes);
        let asset = asset_name();
        let sha256_body = format!("{sha}  {asset}\n");
        let sig_body = Some(sign_sha256_body(&sha256_body, &test_signing_key()));
        let artifact = Arc::new(Mutex::new(MockArtifact {
            binary_bytes,
            sha256_body,
            sig_body,
            truncate_binary_at: None,
        }));
        let (listener, port) = bind_unique_listener();
        listener.set_nonblocking(true).unwrap();
        let stop = Arc::new(AtomicBool::new(false));

        let stop_bg = Arc::clone(&stop);
        let art_bg = Arc::clone(&artifact);
        let handle = thread::spawn(move || {
            let bin_path = format!("/{asset}");
            let sha_path = format!("/{asset}.sha256");
            let sig_path = format!("/{asset}.sha256.sig");
            while !stop_bg.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((mut stream, _)) => {
                        let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
                        let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
                        let mut reader = BufReader::new(stream.try_clone().unwrap());
                        let mut req_line = String::new();
                        if reader.read_line(&mut req_line).is_ok() {
                            let path = req_line.split_whitespace().nth(1).unwrap_or("");
                            // Drain headers.
                            loop {
                                let mut h = String::new();
                                if reader.read_line(&mut h).unwrap_or(0) == 0
                                    || h == "\r\n"
                                    || h == "\n"
                                {
                                    break;
                                }
                            }
                            let (status, content_type, body, advertised_len) = {
                                let guard = art_bg.lock().unwrap();
                                if path == bin_path {
                                    let full_len = guard.binary_bytes.len();
                                    let to_send = match guard.truncate_binary_at {
                                        Some(n) => guard.binary_bytes[..n.min(full_len)].to_vec(),
                                        None => guard.binary_bytes.clone(),
                                    };
                                    ("200 OK", "application/octet-stream", to_send, full_len)
                                } else if path == sha_path {
                                    let b = guard.sha256_body.as_bytes().to_vec();
                                    let n = b.len();
                                    ("200 OK", "text/plain", b, n)
                                } else if path == sig_path {
                                    if let Some(ref sig) = guard.sig_body {
                                        let b = sig.as_bytes().to_vec();
                                        let n = b.len();
                                        ("200 OK", "text/plain", b, n)
                                    } else {
                                        ("404 Not Found", "text/plain", b"not found".to_vec(), 9)
                                    }
                                } else {
                                    ("404 Not Found", "text/plain", b"not found".to_vec(), 9)
                                }
                            };
                            let resp_head = format!(
                                "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {advertised_len}\r\nConnection: close\r\n\r\n"
                            );
                            let _ = stream.write_all(resp_head.as_bytes());
                            let _ = stream.write_all(&body);
                            let _ = stream.flush();
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(20));
                    }
                    Err(_) => break,
                }
            }
        });

        Self {
            port,
            artifact,
            stop,
            handle: Some(handle),
        }
    }

    fn base_url(&self) -> String {
        format!("http://127.0.0.1:{}", self.port)
    }

    fn set_binary(&self, binary_bytes: Vec<u8>) {
        let sha = sha256_hex(&binary_bytes);
        let asset = asset_name();
        let sha256_body = format!("{sha}  {asset}\n");
        let sig_body = Some(sign_sha256_body(&sha256_body, &test_signing_key()));
        let mut guard = self.artifact.lock().unwrap();
        guard.binary_bytes = binary_bytes;
        guard.sha256_body = sha256_body;
        guard.sig_body = sig_body;
    }

    fn set_sha256_raw(&self, sha256_body: String) {
        let sig_body = Some(sign_sha256_body(&sha256_body, &test_signing_key()));
        let mut guard = self.artifact.lock().unwrap();
        guard.sha256_body = sha256_body;
        guard.sig_body = sig_body;
    }

    fn set_sig_raw(&self, sig_body: Option<String>) {
        self.artifact.lock().unwrap().sig_body = sig_body;
    }

    fn set_truncate_binary_at(&self, limit: Option<usize>) {
        self.artifact.lock().unwrap().truncate_binary_at = limit;
    }
}

impl Drop for MockReleaseServer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        let _ = TcpStream::connect(format!("127.0.0.1:{}", self.port));
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

fn wait_for_info_matching<F>(port: u16, token: &str, timeout: Duration, pred: F) -> Value
where
    F: Fn(&Value) -> bool,
{
    let deadline = Instant::now() + timeout;
    let mut last = String::new();
    while Instant::now() < deadline {
        match http_call(port, "GET", "/api/info", Some(token), None) {
            Ok((200, info)) => {
                if pred(&info) {
                    return info;
                }
                last = format!("200 {info}");
            }
            Ok((code, body)) => {
                last = format!("{code} {body}");
            }
            Err(err) => {
                last = err;
            }
        }
        thread::sleep(Duration::from_millis(120));
    }
    panic!("Timed out waiting for /api/info match (last={last})");
}

fn zombie_children_of(parent_pid: u32) -> Vec<String> {
    let mut zombies = Vec::new();
    let Ok(rd) = fs::read_dir("/proc") else {
        return zombies;
    };
    for entry in rd.flatten() {
        let name = entry.file_name();
        let Some(pid_str) = name.to_str() else {
            continue;
        };
        if !pid_str.bytes().all(|b| b.is_ascii_digit()) {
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
        let state = fields.next().unwrap_or("");
        let ppid = fields.next().and_then(|s| s.parse::<u32>().ok());
        if ppid == Some(parent_pid) && state == "Z" {
            let comm = stat
                .find('(')
                .map(|lp| &stat[lp + 1..rparen])
                .unwrap_or("?");
            zombies.push(format!("pid={pid_str} state={state} comm={comm}"));
        }
    }
    zombies
}

fn live_pids_for_home(app_home: &Path) -> Vec<i32> {
    live_pids_for_home_filtered(app_home, None)
}

fn live_pids_for_home_filtered(app_home: &Path, required_arg: Option<&[u8]>) -> Vec<i32> {
    let Ok(rd) = fs::read_dir("/proc") else {
        return Vec::new();
    };
    let needle = format!("AGENTSTERM_HOME={}", app_home.display());
    let mut pids = Vec::new();
    for entry in rd.flatten() {
        let name = entry.file_name();
        let Some(pid_str) = name.to_str() else {
            continue;
        };
        if !pid_str.bytes().all(|b| b.is_ascii_digit()) {
            continue;
        }
        let Ok(pid) = pid_str.parse::<i32>() else {
            continue;
        };
        if let Some(arg_needle) = required_arg {
            let Ok(cmdline) = fs::read(entry.path().join("cmdline")) else {
                continue;
            };
            if !cmdline.split(|&b| b == 0).any(|arg| arg == arg_needle) {
                continue;
            }
        }
        let Ok(environ) = fs::read(entry.path().join("environ")) else {
            continue;
        };
        if !environ.split(|&b| b == 0).any(|kv| kv == needle.as_bytes()) {
            continue;
        }
        if let Ok(stat) = fs::read_to_string(entry.path().join("stat")) {
            if let Some(rparen) = stat.rfind(')') {
                let state = stat
                    .get(rparen + 2..)
                    .and_then(|s| s.split_whitespace().next())
                    .unwrap_or("");
                if state != "Z" {
                    pids.push(pid);
                }
            }
        }
    }
    pids
}

fn has_live_rollback_watch_for_home(app_home: &Path) -> bool {
    !live_pids_for_home_filtered(app_home, Some(b"rollback-watch")).is_empty()
}

fn spawn_installed_daemon(
    iso: &mut IsolatedEnv,
    port: u16,
    release_base_url: &str,
    extra_env: &[(&str, &str)],
) -> String {
    let stderr_path = iso.root.join("daemon-stderr.log");
    let stderr_file = File::create(&stderr_path).expect("create stderr log");
    common::stub_host_clis(&iso.root, None);
    let mut cmd = Command::new(iso.installed_bin());
    cmd.args(["serve", "--host", "127.0.0.1", "--port", &port.to_string()])
        .args(common::trace_args())
        .env("HOME", &iso.root)
        .env("AGENTSTERM_HOME", &iso.app_home)
        .env("AGENTSTERM_NO_SYSTEMD", "1")
        .env("AGENTSTERM_NO_CRON", "1")
        .env("AGENTSTERM_RELEASE_BASE_URL", release_base_url)
        .env("AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE", "1")
        .env(
            "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY",
            test_signing_pubkey_spki_b64(),
        )
        .env_remove("INVOCATION_ID")
        .env_remove("AGENTSTERM_DAEMON_COMMIT")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::from(stderr_file));
    for (k, v) in extra_env {
        cmd.env(k, v);
    }
    let child = spawn_retry_etxtbsy(&mut cmd);
    iso.child = Some(child);

    let deadline = Instant::now() + Duration::from_secs(20);
    let mut last_err = String::new();
    while Instant::now() < deadline {
        if let Some(ref mut ch) = iso.child {
            if let Ok(Some(status)) = ch.try_wait() {
                let stderr_log = fs::read_to_string(&stderr_path).unwrap_or_default();
                panic!("Daemon exited early with {status} on port {port}; stderr:\n{stderr_log}");
            }
        }
        if iso.app_home.join("config.json").is_file() {
            let token = iso.token();
            match http_call(port, "GET", "/api/info", Some(&token), None) {
                Ok((200, _)) => return token,
                Ok((code, body)) => last_err = format!("HTTP {code} {body}"),
                Err(err) => last_err = err,
            }
        }
        thread::sleep(Duration::from_millis(100));
    }
    let stderr_log = fs::read_to_string(&stderr_path).unwrap_or_default();
    panic!(
        "Daemon did not become healthy on port {port} (last_err={last_err}); stderr:\n{stderr_log}"
    );
}

#[test]
fn cli_update_stage_only_full_update_validation_and_prev_rollback() {
    let iso = IsolatedEnv::new("agentsterm-su-cli");
    let port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    let h2 = "2222222222222222222222222222222222222222";
    let v1_bytes = make_wrapper_bytes(&real_bin_path(), h1);
    let v2_bytes = make_wrapper_bytes(&real_bin_path(), h2);
    write_exec_bytes(&iso.installed_bin(), &v1_bytes);

    let mock = MockReleaseServer::start(v2_bytes.clone());

    let run_cli = |bin: &Path, args: &[&str]| {
        let mut cmd = Command::new(bin);
        cmd.args(args)
            .env("HOME", &iso.root)
            .env("AGENTSTERM_HOME", &iso.app_home)
            .env("AGENTSTERM_NO_SYSTEMD", "1")
            .env("AGENTSTERM_NO_CRON", "1")
            .env("AGENTSTERM_RELEASE_BASE_URL", mock.base_url())
            .env("AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE", "1")
            .env(
                "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY",
                test_signing_pubkey_spki_b64(),
            )
            .env_remove("INVOCATION_ID");
        output_retry_etxtbsy(&mut cmd)
    };

    // Invalid version tag rejected with exit 2.
    let bad_tag = run_cli(&iso.installed_bin(), &["update", "../evil"]);
    assert_eq!(bad_tag.status.code(), Some(2));

    // Tampered checksum (signed, matching asset name) rejected for SHA-256 mismatch and installed binary untouched.
    mock.set_sha256_raw(format!(
        "0000000000000000000000000000000000000000000000000000000000000000  {}\n",
        asset_name()
    ));
    let bad_sha = run_cli(
        &iso.installed_bin(),
        &["update", "v0.3.2-2222222", "--stage-only"],
    );
    assert!(!bad_sha.status.success());
    assert!(String::from_utf8_lossy(&bad_sha.stderr).contains("SHA-256 mismatch"));
    assert!(!iso.staged_bin().exists());

    // Restore valid checksum; wrong expected-hash rejected.
    mock.set_binary(v2_bytes);
    let bad_hash = run_cli(
        &iso.installed_bin(),
        &[
            "update",
            "v0.3.2-2222222",
            "--expected-hash",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "--stage-only",
        ],
    );
    assert!(!bad_hash.status.success());
    assert!(String::from_utf8_lossy(&bad_hash.stderr).contains("does not match expected hash"));
    assert!(!iso.staged_bin().exists());

    // --stage-only verifies and stages without touching installed binary or .prev.
    let stage = run_cli(
        &iso.installed_bin(),
        &[
            "update",
            "v0.3.2-2222222",
            "--expected-hash",
            h2,
            "--stage-only",
        ],
    );
    assert!(
        stage.status.success(),
        "stage-only failed:\n{}\n{}",
        String::from_utf8_lossy(&stage.stdout),
        String::from_utf8_lossy(&stage.stderr)
    );
    assert!(iso.staged_bin().is_file());
    assert!(!iso.prev_bin().exists());

    // Full CLI update replaces installed binary, backs up v1 to .prev, and starts v2.
    let port_str = port.to_string();
    let full = run_cli(
        &iso.installed_bin(),
        &[
            "update",
            "v0.3.2-2222222",
            "--expected-hash",
            h2,
            "--host",
            "127.0.0.1",
            "--port",
            &port_str,
        ],
    );
    assert!(
        full.status.success(),
        "full CLI update failed:\n{}\n{}",
        String::from_utf8_lossy(&full.stdout),
        String::from_utf8_lossy(&full.stderr)
    );
    assert!(iso.prev_bin().is_file());

    let token = iso.token();
    let info_v2 = wait_for_info_matching(port, &token, Duration::from_secs(10), |info| {
        info["commit"].as_str() == Some(h2)
    });
    assert_eq!(info_v2["selfUpdate"]["supported"].as_bool(), Some(true));
    assert_eq!(
        info_v2["selfUpdate"]["rollbackAvailable"].as_bool(),
        Some(true)
    );
    assert_eq!(
        info_v2["selfUpdate"]["previousBuildHash"].as_str(),
        Some(h1)
    );

    // Breakglass rollback via `~/.agents-term/bin/agentsterm-daemon.prev rollback --port <port>`.
    let rb = run_cli(
        &iso.prev_bin(),
        &["rollback", "--host", "127.0.0.1", "--port", &port_str],
    );
    assert!(
        rb.status.success(),
        ".prev rollback failed:\n{}\n{}",
        String::from_utf8_lossy(&rb.stdout),
        String::from_utf8_lossy(&rb.stderr)
    );
    let info_v1 = wait_for_info_matching(port, &token, Duration::from_secs(10), |info| {
        info["commit"].as_str() == Some(h1)
    });
    assert_eq!(
        info_v1["selfUpdate"]["rollbackAvailable"].as_bool(),
        Some(false)
    );
}

#[test]
fn http_idle_self_update_execv_preserves_pid_token_tabs_and_rollback() {
    let mut iso = IsolatedEnv::new("agentsterm-su-execv");
    let port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    let h2 = "2222222222222222222222222222222222222222";
    write_exec_bytes(
        &iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h1),
    );

    let mock = MockReleaseServer::start(make_wrapper_bytes(&real_bin_path(), h2));
    let token = spawn_installed_daemon(&mut iso, port, &mock.base_url(), &[]);

    // Auth enforcement on new endpoints.
    assert_eq!(
        http_call(port, "GET", "/api/daemon/update", None, None)
            .unwrap()
            .0,
        401
    );
    assert_eq!(
        http_call(
            port,
            "POST",
            "/api/daemon/update",
            Some("wrong"),
            Some(json!({}))
        )
        .unwrap()
        .0,
        401
    );
    assert_eq!(
        http_call(port, "DELETE", "/api/daemon/update", None, None)
            .unwrap()
            .0,
        401
    );
    assert_eq!(
        http_call(port, "POST", "/api/daemon/rollback", None, Some(json!({})))
            .unwrap()
            .0,
        401
    );

    // HTTP body must NEVER accept a custom release URL.
    let (bad_url_code, bad_url_body) = http_call(
        port,
        "POST",
        "/api/daemon/update",
        Some(&token),
        Some(json!({ "version": "latest", "releaseBaseUrl": "https://evil.example" })),
    )
    .unwrap();
    assert_eq!(bad_url_code, 400);
    assert_eq!(
        bad_url_body["code"].as_str(),
        Some("custom_url_not_allowed")
    );

    // No .prev yet -> rollback returns 409 (not 403 or "Unknown endpoint").
    let (no_rb_code, no_rb_body) = http_call(
        port,
        "POST",
        "/api/daemon/rollback",
        Some(&token),
        Some(json!({})),
    )
    .unwrap();
    assert_eq!(no_rb_code, 409);
    assert_eq!(no_rb_body["code"].as_str(), Some("no_rollback_available"));

    // Create an agent tab and run a turn to verify persistence across in-place execv().
    iso.install_fake_claude();
    let (ct_code, created) = http_call(
        port,
        "POST",
        "/api/tabs",
        Some(&token),
        Some(json!({ "agent": "claude", "title": "Update Persist", "cwd": iso.root.to_string_lossy() })),
    )
    .unwrap();
    assert_eq!(ct_code, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();
    assert_eq!(
        http_call(
            port,
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(&token),
            Some(json!({ "text": "persist check" })),
        )
        .unwrap()
        .0,
        200
    );

    // Wait for shell turn to finish.
    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline {
        let (st, resp) = http_call(
            port,
            "GET",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(&token),
            None,
        )
        .unwrap();
        if st == 200
            && resp["tab"]["status"].as_str() == Some("idle")
            && resp["messages"].as_array().map(|a| a.len()).unwrap_or(0) >= 2
        {
            break;
        }
        thread::sleep(Duration::from_millis(100));
    }

    let pid_before = iso.lock_pid().expect("daemon.lock pid before update");

    // Trigger in-place self-update while idle.
    let (upd_code, upd_body) = http_call(
        port,
        "POST",
        "/api/daemon/update",
        Some(&token),
        Some(json!({ "version": "v0.3.2-2222222", "expectedHash": h2 })),
    )
    .unwrap();
    assert_eq!(upd_code, 202);
    assert_eq!(upd_body["state"].as_str(), Some("checking"));

    // Wait for v2 to come up via in-place execv().
    let info_v2 = wait_for_info_matching(port, &token, Duration::from_secs(15), |info| {
        info["commit"].as_str() == Some(h2)
    });
    assert_eq!(
        info_v2["selfUpdate"]["rollbackAvailable"].as_bool(),
        Some(true)
    );
    assert_eq!(
        info_v2["selfUpdate"]["previousBuildHash"].as_str(),
        Some(h1)
    );
    assert!(info_v2["selfUpdate"]["lastError"].is_null());
    assert!(
        !iso.app_home.join("update-pending.json").exists(),
        "update-pending.json should be cleared once v2 is healthy"
    );

    let pid_after_update = iso.lock_pid().expect("daemon.lock pid after update");
    assert_eq!(
        pid_before, pid_after_update,
        "in-place execv() must preserve daemon PID"
    );

    // Wait for the detached rollback-watch process to confirm health and exit, then verify
    // the upgraded daemon owns zero `<defunct>` zombie child processes (issue #435).
    let log_path = iso.app_home.join("daemon.log");
    let watch_deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < watch_deadline {
        let log_done = fs::read_to_string(&log_path)
            .map(|s| {
                s.contains("rollback-watch confirmed target build")
                    || s.contains("rollback-watch observed update-pending.json cleared")
            })
            .unwrap_or(false);
        if log_done && !has_live_rollback_watch_for_home(&iso.app_home) {
            break;
        }
        thread::sleep(Duration::from_millis(50));
    }
    let daemon_log = fs::read_to_string(&log_path).unwrap_or_default();
    assert!(
        daemon_log.contains("rollback-watch confirmed target build")
            || daemon_log.contains("rollback-watch observed update-pending.json cleared"),
        "expected rollback-watch to confirm health and exit; daemon.log:\n{daemon_log}"
    );
    assert!(
        !has_live_rollback_watch_for_home(&iso.app_home),
        "rollback-watch should have exited after confirming health"
    );
    // Allow any transient startup probe child of v2 to finish being reaped by Tokio, then
    // assert that no permanent zombie child (neither rollback-watch nor pre-execv probes) remains.
    let zombie_deadline = Instant::now() + Duration::from_secs(2);
    let mut zombies = zombie_children_of(pid_after_update as u32);
    while !zombies.is_empty() && Instant::now() < zombie_deadline {
        thread::sleep(Duration::from_millis(50));
        zombies = zombie_children_of(pid_after_update as u32);
    }
    assert!(
        zombies.is_empty(),
        "upgraded daemon pid {pid_after_update} leaked zombie children after rollback-watch exited: {zombies:?}"
    );

    // Verify tab + message survived.
    let (m_code, msgs) = http_call(
        port,
        "GET",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(&token),
        None,
    )
    .unwrap();
    assert_eq!(m_code, 200);
    assert!(msgs["messages"]
        .as_array()
        .unwrap()
        .iter()
        .any(|m| m["text"].as_str().unwrap_or("").contains("SURVIVED_EXECV")));

    // Trigger HTTP rollback back to v1.
    let (rb_code, rb_body) = http_call(
        port,
        "POST",
        "/api/daemon/rollback",
        Some(&token),
        Some(json!({})),
    )
    .unwrap();
    assert_eq!(rb_code, 202);
    assert_eq!(rb_body["state"].as_str(), Some("restarting"));

    let info_v1 = wait_for_info_matching(port, &token, Duration::from_secs(15), |info| {
        info["commit"].as_str() == Some(h1)
    });
    assert_eq!(
        info_v1["selfUpdate"]["rollbackAvailable"].as_bool(),
        Some(false)
    );
    assert_eq!(
        pid_before,
        iso.lock_pid().expect("daemon.lock pid after rollback"),
        "rollback execv() must also preserve daemon PID"
    );
}

#[test]
fn http_active_turn_defer_cancel_and_auto_restart_on_idle() {
    let mut iso = IsolatedEnv::new("agentsterm-su-defer");
    let port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    let h2 = "2222222222222222222222222222222222222222";
    write_exec_bytes(
        &iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h1),
    );

    let mock = MockReleaseServer::start(make_wrapper_bytes(&real_bin_path(), h2));
    let token = spawn_installed_daemon(&mut iso, port, &mock.base_url(), &[]);

    iso.install_fake_claude();
    let (ct_code, created) = http_call(
        port,
        "POST",
        "/api/tabs",
        Some(&token),
        Some(
            json!({ "agent": "claude", "title": "Busy Agent", "cwd": iso.root.to_string_lossy() }),
        ),
    )
    .unwrap();
    assert_eq!(ct_code, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    // Start a long-running turn that signals when started and waits for a gate file.
    let started_file = iso.root.join("turn1.started");
    let gate_file = iso.root.join("turn1.release");
    let cmd1 = format!(
        "GATE:{}:{}:DEFERRED_TURN_DONE",
        started_file.display(),
        gate_file.display()
    );
    assert_eq!(
        http_call(
            port,
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(&token),
            Some(json!({ "text": cmd1 })),
        )
        .unwrap()
        .0,
        200
    );

    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline && !started_file.exists() {
        thread::sleep(Duration::from_millis(50));
    }
    assert!(started_file.exists(), "shell turn did not start");

    // 1. whenBusy: "reject" must return 409 busy.
    let (rej_code, rej_body) = http_call(
        port,
        "POST",
        "/api/daemon/update",
        Some(&token),
        Some(json!({ "version": "v0.3.2-2222222", "whenBusy": "reject" })),
    )
    .unwrap();
    assert_eq!(rej_code, 409);
    assert_eq!(rej_body["code"].as_str(), Some("busy"));
    assert_eq!(rej_body["activeTurnsCount"].as_u64(), Some(1));

    // 2. whenBusy: "defer" stages binary and enters pending_restart without restarting yet.
    let (def_code, _) = http_call(
        port,
        "POST",
        "/api/daemon/update",
        Some(&token),
        Some(json!({ "version": "v0.3.2-2222222", "expectedHash": h2, "whenBusy": "defer" })),
    )
    .unwrap();
    assert_eq!(def_code, 202);

    let wait_pending = |tok: &str| {
        let dl = Instant::now() + Duration::from_secs(10);
        while Instant::now() < dl {
            let (code, st) = http_call(port, "GET", "/api/daemon/update", Some(tok), None).unwrap();
            assert_eq!(code, 200);
            if st["state"].as_str() == Some("pending_restart") {
                return st;
            }
            thread::sleep(Duration::from_millis(80));
        }
        panic!("Timed out waiting for pending_restart");
    };

    let pending_st = wait_pending(&token);
    assert_eq!(
        pending_st["activeTabIds"].as_array().unwrap(),
        &vec![json!(tab_id)]
    );
    assert!(iso.staged_bin().is_file());

    // 3. DELETE /api/daemon/update cancels pending_restart and removes staged file.
    let (del_code, del_body) =
        http_call(port, "DELETE", "/api/daemon/update", Some(&token), None).unwrap();
    assert_eq!(del_code, 200);
    assert_eq!(del_body["state"].as_str(), Some("idle"));
    assert!(!iso.staged_bin().exists());

    // 4. Re-request deferred update while turn is still active, then release the turn so
    //    `on_runner_idle` automatically applies the staged binary!
    let (def2_code, _) = http_call(
        port,
        "POST",
        "/api/daemon/update",
        Some(&token),
        Some(json!({ "version": "v0.3.2-2222222", "expectedHash": h2, "whenBusy": "defer" })),
    )
    .unwrap();
    assert_eq!(def2_code, 202);
    let _ = wait_pending(&token);

    // Release the turn!
    fs::write(&gate_file, b"go").unwrap();

    // Daemon must automatically swap & execv to v2 once the turn completes.
    let info_v2 = wait_for_info_matching(port, &token, Duration::from_secs(15), |info| {
        info["commit"].as_str() == Some(h2)
    });
    assert_eq!(info_v2["commit"].as_str(), Some(h2));

    let (m_code, msgs) = http_call(
        port,
        "GET",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(&token),
        None,
    )
    .unwrap();
    assert_eq!(m_code, 200);
    assert!(msgs["messages"]
        .as_array()
        .unwrap()
        .iter()
        .any(|m| m["text"]
            .as_str()
            .unwrap_or("")
            .contains("DEFERRED_TURN_DONE")));
}

#[test]
fn broken_binary_triggers_auto_rollback_watchdog_and_reports_last_error() {
    let mut iso = IsolatedEnv::new("agentsterm-su-watchdog");
    let port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    let h_bad = "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef";
    write_exec_bytes(
        &iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h1),
    );

    let mock = MockReleaseServer::start(make_broken_serve_bytes(h_bad));
    let token = spawn_installed_daemon(
        &mut iso,
        port,
        &mock.base_url(),
        &[("AGENTSTERM_ROLLBACK_WATCH_TIMEOUT_SECS", "2")],
    );

    let (upd_code, _) = http_call(
        port,
        "POST",
        "/api/daemon/update",
        Some(&token),
        Some(json!({ "version": "v0.3.3-deadbee", "expectedHash": h_bad })),
    )
    .unwrap();
    assert_eq!(upd_code, 202);

    // The broken binary exits immediately on `serve`; the `.prev` watchdog detects the timeout
    // after 2s, restores v1, restarts it, and writes update-last-error.json.
    let recovered = wait_for_info_matching(port, &token, Duration::from_secs(15), |info| {
        info["commit"].as_str() == Some(h1) && info["selfUpdate"]["lastError"].is_string()
    });
    let last_err = recovered["selfUpdate"]["lastError"].as_str().unwrap();
    assert!(
        last_err.contains("automatically rolled back"),
        "unexpected lastError: {last_err}"
    );
    assert!(!iso.app_home.join("update-pending.json").exists());
}

#[test]
fn disabled_self_update_returns_409_never_403() {
    let mut iso = IsolatedEnv::new("agentsterm-su-disabled");
    let port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    write_exec_bytes(
        &iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h1),
    );

    let mock = MockReleaseServer::start(make_wrapper_bytes(&real_bin_path(), h1));
    let token = spawn_installed_daemon(
        &mut iso,
        port,
        &mock.base_url(),
        &[("AGENTSTERM_DISABLE_SELF_UPDATE", "1")],
    );

    let (info_code, info) = http_call(port, "GET", "/api/info", Some(&token), None).unwrap();
    assert_eq!(info_code, 200);
    assert_eq!(info["selfUpdate"]["supported"].as_bool(), Some(false));

    let (upd_code, upd_body) = http_call(
        port,
        "POST",
        "/api/daemon/update",
        Some(&token),
        Some(json!({ "version": "latest" })),
    )
    .unwrap();
    assert_eq!(upd_code, 409);
    assert_eq!(upd_body["code"].as_str(), Some("self_update_disabled"));
}

#[test]
fn pending_restart_with_force_promotes_staged_immediately() {
    let mut iso = IsolatedEnv::new("agentsterm-su-force-promote");
    let port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    let h2 = "2222222222222222222222222222222222222222";
    write_exec_bytes(
        &iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h1),
    );

    let mock = MockReleaseServer::start(make_wrapper_bytes(&real_bin_path(), h2));
    let token = spawn_installed_daemon(&mut iso, port, &mock.base_url(), &[]);

    iso.install_fake_claude();
    let (ct_code, created) = http_call(
        port,
        "POST",
        "/api/tabs",
        Some(&token),
        Some(json!({ "agent": "claude", "title": "Force Promote", "cwd": iso.root.to_string_lossy() })),
    )
    .unwrap();
    assert_eq!(ct_code, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let started_file = iso.root.join("force.started");
    let cmd = format!("SLEEP:{}", started_file.display());
    assert_eq!(
        http_call(
            port,
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(&token),
            Some(json!({ "text": cmd })),
        )
        .unwrap()
        .0,
        200
    );
    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline && !started_file.exists() {
        thread::sleep(Duration::from_millis(50));
    }
    assert!(started_file.exists());

    // Defer update while busy.
    assert_eq!(
        http_call(
            port,
            "POST",
            "/api/daemon/update",
            Some(&token),
            Some(json!({ "version": "v0.3.2-2222222", "expectedHash": h2, "whenBusy": "defer" })),
        )
        .unwrap()
        .0,
        202
    );
    let dl = Instant::now() + Duration::from_secs(10);
    while Instant::now() < dl {
        let (_, st) = http_call(port, "GET", "/api/daemon/update", Some(&token), None).unwrap();
        if st["state"].as_str() == Some("pending_restart") {
            break;
        }
        thread::sleep(Duration::from_millis(80));
    }

    // Break the mock server checksum to prove `whenBusy: "force"` promotes the ALREADY-STAGED binary
    // without re-downloading!
    mock.set_sha256_raw("corrupt\n".to_string());

    let (force_code, force_body) = http_call(
        port,
        "POST",
        "/api/daemon/update",
        Some(&token),
        Some(json!({ "version": "v0.3.2-2222222", "whenBusy": "force" })),
    )
    .unwrap();
    assert_eq!(force_code, 202);
    assert_eq!(force_body["state"].as_str(), Some("restarting"));

    let info_v2 = wait_for_info_matching(port, &token, Duration::from_secs(15), |info| {
        info["commit"].as_str() == Some(h2)
    });
    assert_eq!(info_v2["commit"].as_str(), Some(h2));
}

#[test]
fn startup_crash_loop_guard_restores_prev_and_execs_it() {
    let mut iso = IsolatedEnv::new("agentsterm-su-crashloop");
    let port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    let h2 = "2222222222222222222222222222222222222222";
    write_exec_bytes(&iso.prev_bin(), &make_wrapper_bytes(&real_bin_path(), h1));
    write_exec_bytes(
        &iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h2),
    );
    fs::write(
        iso.app_home.join("update-prev.json"),
        json!({ "buildHash": h1, "version": "0.3.0", "savedAt": 1 }).to_string(),
    )
    .unwrap();
    // Pre-seed update-pending.json with attempts=2 to simulate crash-looping v2.
    fs::write(
        iso.app_home.join("update-pending.json"),
        json!({ "targetHash": h2, "previousHash": h1, "startedAt": 1, "attempts": 2 }).to_string(),
    )
    .unwrap();

    let token = spawn_installed_daemon(&mut iso, port, "http://127.0.0.1:1", &[]);
    let info = wait_for_info_matching(port, &token, Duration::from_secs(10), |info| {
        info["commit"].as_str() == Some(h1)
    });
    assert_eq!(info["commit"].as_str(), Some(h1));
    assert!(
        info["selfUpdate"]["lastError"]
            .as_str()
            .unwrap_or("")
            .contains("crash-looped"),
        "expected crash-loop lastError, got: {}",
        info["selfUpdate"]
    );
    assert!(!iso.app_home.join("update-pending.json").exists());
}

#[test]
fn self_update_enforces_https_ed25519_signature_and_never_executes_untrusted_binary() {
    let iso = IsolatedEnv::new("agentsterm-su-sec");
    let h1 = "1111111111111111111111111111111111111111";
    let expected_hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    let wrong_hash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    write_exec_bytes(
        &iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h1),
    );

    let sentinel = iso.root.join("executed-sentinel");
    let malicious_bytes = format!(
        "#!/bin/sh\n# AGENTSTERM_BUILD_HASH_V1:{wrong_hash}:END\ntouch \"{}\"\necho \"{expected_hash}\"\n",
        sentinel.display()
    )
    .into_bytes();
    let mock = MockReleaseServer::start(malicious_bytes.clone());

    // 1. Plain HTTP without AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE=1 is rejected.
    let mut http_cmd = Command::new(iso.installed_bin());
    http_cmd
        .args(["update", "v0.3.2-aaaaaaa", "--stage-only"])
        .env("HOME", &iso.root)
        .env("AGENTSTERM_HOME", &iso.app_home)
        .env("AGENTSTERM_RELEASE_BASE_URL", mock.base_url())
        .env_remove("AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE")
        .env_remove("AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY");
    let http_out = output_retry_etxtbsy(&mut http_cmd);
    assert!(!http_out.status.success());
    assert!(
        String::from_utf8_lossy(&http_out.stderr).contains("HTTPS is required"),
        "stderr: {}",
        String::from_utf8_lossy(&http_out.stderr)
    );
    assert!(!sentinel.exists());

    // 2. Valid loopback HTTP opt-in + signed wrong-hash binary: rejected WITHOUT executing!
    let mut wrong_hash_cmd = Command::new(iso.installed_bin());
    wrong_hash_cmd
        .args([
            "update",
            "v0.3.2-aaaaaaa",
            "--expected-hash",
            expected_hash,
            "--stage-only",
        ])
        .env("HOME", &iso.root)
        .env("AGENTSTERM_HOME", &iso.app_home)
        .env("AGENTSTERM_RELEASE_BASE_URL", mock.base_url())
        .env("AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE", "1")
        .env(
            "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY",
            test_signing_pubkey_spki_b64(),
        );
    let wrong_hash_out = output_retry_etxtbsy(&mut wrong_hash_cmd);
    assert!(!wrong_hash_out.status.success());
    assert!(
        String::from_utf8_lossy(&wrong_hash_out.stderr).contains("does not match expected hash"),
        "stderr: {}",
        String::from_utf8_lossy(&wrong_hash_out.stderr)
    );
    assert!(
        !sentinel.exists(),
        "malicious downloaded binary MUST NEVER be executed when expectedHash mismatches"
    );
    assert!(!iso.staged_bin().exists());

    // 3. Tampered Ed25519 signature is rejected before staging.
    mock.set_sig_raw(Some(format!(
        "{}\n",
        base64::engine::general_purpose::STANDARD.encode([0u8; 64])
    )));
    let mut bad_sig_cmd = Command::new(iso.installed_bin());
    bad_sig_cmd
        .args(["update", "v0.3.2-bbbbbbb", "--stage-only"])
        .env("HOME", &iso.root)
        .env("AGENTSTERM_HOME", &iso.app_home)
        .env("AGENTSTERM_RELEASE_BASE_URL", mock.base_url())
        .env("AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE", "1")
        .env(
            "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY",
            test_signing_pubkey_spki_b64(),
        );
    let bad_sig_out = output_retry_etxtbsy(&mut bad_sig_cmd);
    assert!(!bad_sig_out.status.success());
    assert!(
        String::from_utf8_lossy(&bad_sig_out.stderr)
            .contains("Ed25519 signature verification failed"),
        "stderr: {}",
        String::from_utf8_lossy(&bad_sig_out.stderr)
    );
    assert!(!sentinel.exists());
    assert!(!iso.staged_bin().exists());

    // 4. Missing .sha256.sig (404) is rejected.
    mock.set_sig_raw(None);
    let mut missing_sig_cmd = Command::new(iso.installed_bin());
    missing_sig_cmd
        .args(["update", "v0.3.2-bbbbbbb", "--stage-only"])
        .env("HOME", &iso.root)
        .env("AGENTSTERM_HOME", &iso.app_home)
        .env("AGENTSTERM_RELEASE_BASE_URL", mock.base_url())
        .env("AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE", "1")
        .env(
            "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY",
            test_signing_pubkey_spki_b64(),
        );
    let missing_sig_out = output_retry_etxtbsy(&mut missing_sig_cmd);
    assert!(!missing_sig_out.status.success());
    assert!(!sentinel.exists());
    assert!(!iso.staged_bin().exists());
}

#[test]
fn truncated_http_download_disconnect_fails_cleanly_without_touching_installed() {
    let iso = IsolatedEnv::new("agentsterm-su-trunc-dl");
    let h1 = "1111111111111111111111111111111111111111";
    let h2 = "2222222222222222222222222222222222222222";
    let v1_bytes = make_wrapper_bytes(&real_bin_path(), h1);
    let v2_bytes = make_wrapper_bytes(&real_bin_path(), h2);
    write_exec_bytes(&iso.installed_bin(), &v1_bytes);

    let mock = MockReleaseServer::start(v2_bytes.clone());
    // Advertise full Content-Length + valid signed SHA-256, but drop connection mid-body.
    mock.set_truncate_binary_at(Some(v2_bytes.len() / 2));

    let mut cmd = Command::new(iso.installed_bin());
    cmd.args([
        "update",
        "v0.3.2-2222222",
        "--expected-hash",
        h2,
        "--stage-only",
    ])
    .env("HOME", &iso.root)
    .env("AGENTSTERM_HOME", &iso.app_home)
    .env("AGENTSTERM_RELEASE_BASE_URL", mock.base_url())
    .env("AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE", "1")
    .env(
        "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY",
        test_signing_pubkey_spki_b64(),
    );
    let out = output_retry_etxtbsy(&mut cmd);
    assert!(
        !out.status.success(),
        "truncated download should have failed"
    );
    assert!(!iso.staged_bin().exists(), "no staged binary should remain");
    assert_eq!(
        fs::read(iso.installed_bin()).unwrap(),
        v1_bytes,
        "installed binary must remain untouched"
    );
    // TempDirGuard must clean up its temporary download directory on error.
    let tmp_entries: Vec<_> = fs::read_dir(iso.app_home.join("tmp"))
        .map(|rd| rd.flatten().collect())
        .unwrap_or_default();
    assert!(
        tmp_entries.is_empty(),
        "expected empty tmp/ after failed download, got {tmp_entries:?}"
    );
}

#[test]
fn interrupted_rollback_and_corrupt_pending_json_recover_cleanly_on_boot() {
    // 1. Pre-stage a crash between `restore_prev_into_installed()` and `clear_pending_update()`,
    //    plus orphaned temp files & stale `self-update-*` directory.
    {
        let mut iso = IsolatedEnv::new("agentsterm-su-post-restore-crash");
        let port = free_port();
        let h1 = "1111111111111111111111111111111111111111";
        let h2 = "2222222222222222222222222222222222222222";
        write_exec_bytes(&iso.prev_bin(), &make_wrapper_bytes(&real_bin_path(), h1));
        write_exec_bytes(
            &iso.installed_bin(),
            &make_wrapper_bytes(&real_bin_path(), h1),
        );
        fs::write(
            iso.app_home.join("update-pending.json"),
            json!({ "targetHash": h2, "previousHash": h1, "startedAt": 1, "attempts": 2 })
                .to_string(),
        )
        .unwrap();
        fs::write(
            iso.app_home.join("update-last-error.json"),
            json!({ "error": "previous rollback reason", "targetHash": h2, "recordedAt": 1 })
                .to_string(),
        )
        .unwrap();
        let stale_tmp = iso.app_home.join("bin/.agentsterm-daemon.tmp.999999.1");
        let stale_dir = iso.app_home.join("tmp/self-update-999999-2");
        fs::create_dir_all(&stale_dir).unwrap();
        fs::write(&stale_tmp, b"partial").unwrap();

        let token = spawn_installed_daemon(&mut iso, port, "http://127.0.0.1:1", &[]);
        let info = wait_for_info_matching(port, &token, Duration::from_secs(10), |info| {
            info["commit"].as_str() == Some(h1)
        });
        assert_eq!(info["commit"].as_str(), Some(h1));
        assert_eq!(
            info["selfUpdate"]["lastError"].as_str(),
            Some("previous rollback reason")
        );
        assert!(
            !iso.app_home.join("update-pending.json").exists(),
            "stale update-pending.json must be cleared after interrupted rollback"
        );
        assert!(!stale_tmp.exists(), "stale bin tmp file must be swept");
        assert!(!stale_dir.exists(), "stale self-update dir must be swept");
    }

    // 2. Corrupt/truncated `update-pending.json` recovers cleanly without crashing daemon startup.
    {
        let mut iso = IsolatedEnv::new("agentsterm-su-corrupt-pending");
        let port = free_port();
        let h1 = "1111111111111111111111111111111111111111";
        write_exec_bytes(
            &iso.installed_bin(),
            &make_wrapper_bytes(&real_bin_path(), h1),
        );
        fs::write(
            iso.app_home.join("update-pending.json"),
            b"{\"targetHash\":\"truncated",
        )
        .unwrap();

        let token = spawn_installed_daemon(&mut iso, port, "http://127.0.0.1:1", &[]);
        let info = wait_for_info_matching(port, &token, Duration::from_secs(10), |info| {
            info["commit"].as_str() == Some(h1)
        });
        assert_eq!(info["commit"].as_str(), Some(h1));
        assert!(
            !iso.app_home.join("update-pending.json").exists(),
            "corrupt update-pending.json must be cleaned up on startup"
        );
    }
}

#[test]
fn cli_update_auto_rolls_back_on_broken_binary_and_clears_pending() {
    let iso = IsolatedEnv::new("agentsterm-su-cli-rollback");
    let port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    let h_bad = "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef";
    let v1_bytes = make_wrapper_bytes(&real_bin_path(), h1);
    write_exec_bytes(&iso.installed_bin(), &v1_bytes);

    let mock = MockReleaseServer::start(make_broken_serve_bytes(h_bad));
    let port_str = port.to_string();
    let mut cmd = Command::new(iso.installed_bin());
    cmd.args([
        "update",
        "v0.3.3-deadbee",
        "--expected-hash",
        h_bad,
        "--host",
        "127.0.0.1",
        "--port",
        &port_str,
    ])
    .env("HOME", &iso.root)
    .env("AGENTSTERM_HOME", &iso.app_home)
    .env("AGENTSTERM_NO_SYSTEMD", "1")
    .env("AGENTSTERM_NO_CRON", "1")
    .env("AGENTSTERM_RELEASE_BASE_URL", mock.base_url())
    .env("AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE", "1")
    .env(
        "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY",
        test_signing_pubkey_spki_b64(),
    )
    .env_remove("INVOCATION_ID");

    let out = output_retry_etxtbsy(&mut cmd);
    assert_eq!(out.status.code(), Some(4));
    assert!(!iso.app_home.join("update-pending.json").exists());
    assert_eq!(
        fs::read(iso.installed_bin()).unwrap(),
        v1_bytes,
        "CLI auto-rollback must restore healthy v1 binary"
    );

    let token = iso.token();
    let info = wait_for_info_matching(port, &token, Duration::from_secs(10), |info| {
        info["commit"].as_str() == Some(h1)
    });
    assert!(info["selfUpdate"]["lastError"]
        .as_str()
        .unwrap_or("")
        .contains("failed during install"));
}

#[test]
fn install_force_restart_refuses_to_signal_unrelated_or_other_home_daemon_pids() {
    // Start a real daemon under `other_iso` (`AGENTSTERM_HOME = other_iso.app_home`).
    let mut other_iso = IsolatedEnv::new("agentsterm-pid-other-home");
    let other_port = free_port();
    let h1 = "1111111111111111111111111111111111111111";
    write_exec_bytes(
        &other_iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h1),
    );
    let other_token = spawn_installed_daemon(&mut other_iso, other_port, "http://127.0.0.1:1", &[]);
    let other_daemon_pid = other_iso
        .lock_pid()
        .expect("other_iso daemon.lock should contain live daemon PID");

    // Prepare a second isolated home whose stale `daemon.pid` points at `other_iso`'s live daemon.
    let target_iso = IsolatedEnv::new("agentsterm-pid-target-home");
    let target_port = free_port();
    let target_port_str = target_port.to_string();
    write_exec_bytes(
        &target_iso.installed_bin(),
        &make_wrapper_bytes(&real_bin_path(), h1),
    );
    fs::write(
        target_iso.app_home.join("daemon.pid"),
        format!("{other_daemon_pid}\n"),
    )
    .unwrap();

    let mut install_cmd = Command::new(target_iso.installed_bin());
    install_cmd
        .args([
            "install",
            "--host",
            "127.0.0.1",
            "--port",
            &target_port_str,
            "--force-restart",
        ])
        .env("HOME", &target_iso.root)
        .env("AGENTSTERM_HOME", &target_iso.app_home)
        .env("AGENTSTERM_NO_SYSTEMD", "1")
        .env("AGENTSTERM_NO_CRON", "1")
        .env_remove("INVOCATION_ID");
    let out = output_retry_etxtbsy(&mut install_cmd);
    assert!(
        out.status.success(),
        "install failed:\nstdout={}\nstderr={}",
        String::from_utf8_lossy(&out.stdout),
        String::from_utf8_lossy(&out.stderr)
    );

    // `other_iso`'s daemon MUST still be alive and healthy with the exact same PID!
    assert_eq!(
        unsafe { libc::kill(other_daemon_pid, 0) },
        0,
        "install in target_iso must not signal daemon running under another AGENTSTERM_HOME"
    );
    let (code, _) = http_call(other_port, "GET", "/api/info", Some(&other_token), None).unwrap();
    assert_eq!(code, 200);

    // Also verify `target_iso`'s own detached daemon came up with a distinct PID and is healthy.
    let target_token = target_iso.token();
    let target_pid = target_iso
        .lock_pid()
        .expect("target_iso daemon.lock should exist");
    assert_ne!(target_pid, other_daemon_pid);
    let (t_code, _) =
        http_call(target_port, "GET", "/api/info", Some(&target_token), None).unwrap();
    assert_eq!(t_code, 200);
}
