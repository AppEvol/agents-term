//! Helpers shared by the daemon integration test files.
//!
//! Each integration test binary under `daemon/tests/` compiles this module as a separate crate
//! and only uses a subset of the helpers, so unused-item lints are silenced here.

#![allow(dead_code)]

pub mod chaos_proxy;
pub mod daemon;
pub mod http;
pub mod ws;

use std::collections::HashSet;
use std::ffi::OsString;
use std::fs;
use std::net::TcpListener;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};

pub fn bin_path() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_agentsterm-daemon"))
}

fn used_ports() -> &'static Mutex<HashSet<u16>> {
    static PORTS: OnceLock<Mutex<HashSet<u16>>> = OnceLock::new();
    PORTS.get_or_init(|| Mutex::new(HashSet::new()))
}

/// Binds an ephemeral loopback listener whose port has not been handed out yet in this process,
/// avoiding port-reuse races across parallel integration tests.
pub fn bind_unique_listener() -> (TcpListener, u16) {
    let mut used = used_ports().lock().unwrap();
    let mut held = Vec::new();
    loop {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        if used.insert(port) {
            drop(held);
            return (listener, port);
        }
        held.push(listener);
    }
}

pub fn free_port() -> u16 {
    let (listener, port) = bind_unique_listener();
    drop(listener);
    port
}

/// RAII guard for an integration-test scratch directory under `std::env::temp_dir()`.
///
/// Removes the directory automatically on drop (including on assertion panics). Declaring
/// `let home = make_temp_dir(...)` before `TestDaemon::start(&home, ...)` ensures the daemon
/// shuts down before `home` is removed.
pub struct TempDir(Option<PathBuf>);

impl TempDir {
    /// Consumes the guard and returns the underlying path without deleting it on drop.
    pub fn into_path(mut self) -> PathBuf {
        self.0.take().expect("TempDir path already taken")
    }
}

impl std::ops::Deref for TempDir {
    type Target = Path;

    fn deref(&self) -> &Self::Target {
        self.0.as_deref().expect("TempDir path already taken")
    }
}

impl AsRef<Path> for TempDir {
    fn as_ref(&self) -> &Path {
        self
    }
}

impl AsRef<std::ffi::OsStr> for TempDir {
    fn as_ref(&self) -> &std::ffi::OsStr {
        self.as_os_str()
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = fs::remove_dir_all(path);
        }
    }
}

pub fn make_temp_dir(prefix: &str) -> TempDir {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let seq = COUNTER.fetch_add(1, Ordering::Relaxed);
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!("{prefix}-{}-{nanos}-{seq}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    TempDir(Some(dir))
}

/// Writes an executable file (mode `0755`).
pub fn write_exec(path: &Path, body: &str) {
    fs::write(path, body).unwrap();
    fs::set_permissions(path, fs::Permissions::from_mode(0o755)).unwrap();
}

/// Arguments that make a test daemon record a Perfetto trace from startup.
///
/// Empty unless `AGENTSTERM_TEST_TRACE_DIR` names a folder, as it does in CI. Each test
/// gets its own subfolder, named after the test, so a trace is easy to match to its test.
pub fn trace_args() -> Vec<OsString> {
    let Some(base) = std::env::var_os("AGENTSTERM_TEST_TRACE_DIR").filter(|v| !v.is_empty()) else {
        return Vec::new();
    };
    let test = std::thread::current()
        .name()
        .unwrap_or("unnamed")
        .replace("::", ".");
    vec!["--trace-dir".into(), PathBuf::from(base).join(test).into()]
}

/// Gives a test daemon's home a `gh` that reports "not signed in", unless the test has put its
/// own there. `~/.local/bin` comes before the system folders in the daemon's `PATH`.
///
/// Without it the daemon runs the host's `gh auth token` with the temporary home, which on some
/// machines waits a long time for a credential store and holds up `/api/info` and snapshots.
pub fn stub_gh(home: &Path) {
    stub_cli(home, "gh");
}

/// Gives a test daemon's home stub host CLIs (`gh`, `agy`, `claude`, `codex`) unless the test
/// already placed a binary of that name in `$HOME/.local/bin` or `extra_bin`.
///
/// Without these stubs, a host with those CLIs installed spawns the real binaries during
/// background model/status discovery with `HOME=<temp_dir>`, which can launch detached updaters
/// or write `.gemini`/`.claude` files back into `<temp_dir>` after the test removes it.
pub fn stub_host_clis(home: &Path, extra_bin: Option<&Path>) {
    for bin in ["gh", "agy", "claude", "codex"] {
        if extra_bin.is_some_and(|dir| dir.join(bin).exists()) {
            continue;
        }
        stub_cli(home, bin);
    }
}

fn stub_cli(home: &Path, name: &str) {
    let path = home.join(".local/bin").join(name);
    if path.exists() {
        return;
    }
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(&path, "#!/bin/sh\nexit 1\n").unwrap();
    fs::set_permissions(&path, fs::Permissions::from_mode(0o755)).unwrap();
}
