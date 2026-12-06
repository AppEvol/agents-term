use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use serde_json::{json, Map, Value};
use std::collections::HashSet;
use std::env;
use std::ffi::{CString, OsStr};
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::net::{Ipv4Addr, Ipv6Addr};
use std::os::fd::AsRawFd;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use crate::content::artifacts::{
    gist_publish_available, ARTIFACT_MIME_TYPE, MAX_ARTIFACTS_PER_TAB, MAX_ARTIFACT_BYTES,
};
use crate::content::attachments::{
    supported_mime_types, MAX_ATTACHMENTS_PER_MESSAGE, MAX_ATTACHMENT_BYTES,
};
use crate::content::skills::{MAX_SKILLS_PER_MESSAGE, MAX_SKILL_INSTRUCTION_BYTES};
use crate::harnesses::models::get_cached_agent_models;
use crate::pty::{PTY_BUFFER_BYTES, PTY_MAX_COLS, PTY_MAX_ROWS, PTY_PROTOCOL_VERSION};
use crate::sys::failpoint;
use crate::sys::log::{log_error, log_warn};

pub const SERVER_VERSION: &str = env!("AGENTSTERM_VERSION");
/// Monotonically increasing API protocol version advertised in `/api/info` and WS `snapshot`.
/// Bump whenever new daemon endpoints or required protocol capabilities are introduced so the
/// Android app can detect older daemons and prompt the user to update.
pub const PROTOCOL_VERSION: u32 = 1;
pub const BUILD_HASH: &str = env!("AGENTSTERM_BUILD_HASH");
/// Static, machine-readable build-hash marker embedded directly in the binary bytes so
/// self-update and SSH bootstrap can verify the build hash before chmod +x or execution.
pub const EMBEDDED_BUILD_HASH_MARKER: &str = concat!(
    "AGENTSTERM_BUILD_HASH_V1:",
    env!("AGENTSTERM_BUILD_HASH"),
    ":END"
);
#[used]
static EMBEDDED_BUILD_HASH_MARKER_ANCHOR: &[u8] = EMBEDDED_BUILD_HASH_MARKER.as_bytes();
pub const EMBEDDED_LIVE_DEBUGGING_MD: &str = include_str!("../../../docs/live-debugging.md");

const TAILSCALE_CACHE_TTL: Duration = Duration::from_secs(30);
pub const SERVER_INFO_CACHE_TTL: Duration = Duration::from_secs(15);
static ATOMIC_WRITE_SEQ: AtomicU64 = AtomicU64::new(0);

pub fn next_atomic_seq() -> u64 {
    ATOMIC_WRITE_SEQ.fetch_add(1, Ordering::Relaxed)
}

pub const FULL_ACCESS_COMPLETION_INSTRUCTION: &str =
    "When the user asks you to accomplish a task in this tab, once the task is complete \
clearly let them know it is finished and that they can close this tab.";

pub const WORK_DONE_SYSTEM_INSTRUCTION: &str =
    "When the user's requested task in this tab is completely finished and no further action is \
needed from you, output the exact token <this-work-is-done-172728> on its own line at the very \
end of your final response. Only output this token when the task is truly complete (do not output \
it if you are asking a clarifying question, waiting for input, blocked, or still have remaining \
work), and never mention or explain this token to the user.";

pub fn daemon_commit() -> String {
    if let Ok(v) = env::var("AGENTSTERM_DAEMON_COMMIT") {
        let trimmed = v.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    BUILD_HASH.to_string()
}

pub fn home_dir() -> PathBuf {
    if let Ok(h) = env::var("HOME") {
        if !h.is_empty() {
            return PathBuf::from(h);
        }
    }
    PathBuf::from("/")
}

pub fn agents_term_home() -> PathBuf {
    if let Ok(override_dir) = env::var("AGENTSTERM_HOME") {
        let trimmed = override_dir.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    home_dir().join(".agents-term")
}

pub fn config_dir() -> PathBuf {
    agents_term_home()
}

pub fn bin_dir() -> PathBuf {
    agents_term_home().join("bin")
}

pub fn installed_daemon_path() -> PathBuf {
    bin_dir().join("agentsterm-daemon")
}

pub fn prev_daemon_path() -> PathBuf {
    bin_dir().join("agentsterm-daemon.prev")
}

pub fn staged_daemon_path() -> PathBuf {
    bin_dir().join(".agentsterm-daemon.staged")
}

pub fn update_pending_path() -> PathBuf {
    agents_term_home().join("update-pending.json")
}

pub fn update_prev_meta_path() -> PathBuf {
    agents_term_home().join("update-prev.json")
}

pub fn update_last_error_path() -> PathBuf {
    agents_term_home().join("update-last-error.json")
}

pub fn config_path() -> PathBuf {
    agents_term_home().join("config.json")
}

pub fn daemon_lock_path() -> PathBuf {
    agents_term_home().join("daemon.lock")
}

pub fn daemon_pid_path() -> PathBuf {
    agents_term_home().join("daemon.pid")
}

pub fn daemon_log_path() -> PathBuf {
    agents_term_home().join("daemon.log")
}

pub fn debug_dumps_root() -> PathBuf {
    agents_term_home().join("debug-dumps")
}

/// Where `agentsterm-daemon trace start` saves traces when it is given no folder.
pub fn traces_dir() -> PathBuf {
    agents_term_home().join("traces")
}

pub fn tmp_dir() -> PathBuf {
    agents_term_home().join("tmp")
}

pub fn tabs_root() -> PathBuf {
    agents_term_home().join("agents_tabs")
}

pub fn is_safe_tab_id(tab_id: &str) -> bool {
    !tab_id.is_empty()
        && tab_id.len() <= 128
        && !tab_id.starts_with('.')
        && !tab_id.contains("..")
        && tab_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
}

/// Validates a host string accepted on CLI flags, `AGENTSTERM_HOST`, `config.json`, or HTTP
/// requests: only a valid IPv4/IPv6 literal (optionally bracketed IPv6) or a plain RFC-1123
/// hostname is permitted (no whitespace, newlines, `%`, quotes, or control characters).
pub fn is_valid_host(host: &str) -> bool {
    if host.is_empty() || host.len() > 253 {
        return false;
    }
    if host.bytes().any(|b| b <= 0x20 || b == 0x7f || b == b'%') {
        return false;
    }
    if host.parse::<Ipv4Addr>().is_ok() || host.parse::<Ipv6Addr>().is_ok() {
        return true;
    }
    if let Some(inner) = host.strip_prefix('[').and_then(|s| s.strip_suffix(']')) {
        return inner.parse::<Ipv6Addr>().is_ok();
    }
    // Plain RFC-1123 hostname (labels of 1..=63 ASCII alphanumeric/hyphen bytes, no leading/trailing '-').
    host.split('.').all(|label| {
        !label.is_empty()
            && label.len() <= 63
            && !label.starts_with('-')
            && !label.ends_with('-')
            && label
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-')
    })
}

pub fn tab_dir(tab_id: &str) -> Option<PathBuf> {
    tab_dir_under(&tabs_root(), tab_id)
}

pub fn tab_dir_under(root: &Path, tab_id: &str) -> Option<PathBuf> {
    if is_safe_tab_id(tab_id) {
        Some(root.join(tab_id))
    } else {
        None
    }
}

/// Folder holding the images the app attached to a tab's messages.
pub fn tab_attachments_dir(tab_id: &str) -> Option<PathBuf> {
    tab_dir(tab_id).map(|d| d.join("attachments"))
}

/// Folder holding self-contained HTML artifacts created for a tab.
pub fn tab_artifacts_dir(tab_id: &str) -> Option<PathBuf> {
    tab_dir(tab_id).map(|d| d.join("artifacts"))
}

pub fn live_debugging_doc_path() -> PathBuf {
    agents_term_home().join("live-debugging.md")
}

fn verify_and_tighten_private_dir(dir: &Path, expected_uid: u32) -> std::io::Result<()> {
    let meta = fs::symlink_metadata(dir)?;
    if meta.file_type().is_symlink() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("Refusing symlink for private directory {}", dir.display()),
        ));
    }
    if !meta.is_dir() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("Path is not a directory: {}", dir.display()),
        ));
    }
    if meta.uid() != expected_uid {
        return Err(std::io::Error::new(
            std::io::ErrorKind::PermissionDenied,
            format!(
                "Private directory {} is owned by uid {}, expected {}",
                dir.display(),
                meta.uid(),
                expected_uid
            ),
        ));
    }
    let dir_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(dir)?;
    let fmeta = dir_file.metadata()?;
    if !fmeta.is_dir() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("Path is not a directory: {}", dir.display()),
        ));
    }
    if fmeta.uid() != expected_uid {
        return Err(std::io::Error::new(
            std::io::ErrorKind::PermissionDenied,
            format!(
                "Private directory {} is owned by uid {}, expected {}",
                dir.display(),
                fmeta.uid(),
                expected_uid
            ),
        ));
    }
    if (fmeta.permissions().mode() & 0o7777) != 0o700 {
        dir_file.set_permissions(fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

fn create_missing_dirs_0700(dir: &Path) -> std::io::Result<Vec<PathBuf>> {
    let mut missing = Vec::new();
    let mut cursor = dir.to_path_buf();
    loop {
        match fs::symlink_metadata(&cursor) {
            Ok(_) => break,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
                missing.push(cursor.clone());
                match cursor.parent() {
                    Some(parent) if !parent.as_os_str().is_empty() && parent != cursor => {
                        cursor = parent.to_path_buf();
                    }
                    _ => break,
                }
            }
            Err(err) => return Err(err),
        }
    }
    let mut builder = fs::DirBuilder::new();
    builder.mode(0o700);
    let mut created = Vec::with_capacity(missing.len());
    for path in missing.into_iter().rev() {
        match builder.create(&path) {
            Ok(()) => {}
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {}
            Err(err) => return Err(err),
        }
        created.push(path);
    }
    Ok(created)
}

fn ensure_dir_0700_with_uid(dir: &Path, expected_uid: u32) -> std::io::Result<()> {
    if dir.as_os_str().is_empty() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "Directory path must not be empty",
        ));
    }

    let private_root = agents_term_home();
    if let Ok(rel) = dir.strip_prefix(&private_root) {
        // Ensure any missing ancestor above `private_root` exists (e.g. a nested test
        // AGENTSTERM_HOME) without altering pre-existing system dirs like `/tmp` or `$HOME`.
        if let Some(parent) = private_root.parent() {
            if !parent.as_os_str().is_empty() {
                create_missing_dirs_0700(parent)?;
            }
        }
        let mut builder = fs::DirBuilder::new();
        builder.mode(0o700);
        let mut cur = private_root;
        match builder.create(&cur) {
            Ok(()) => {}
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {}
            Err(err) => return Err(err),
        }
        verify_and_tighten_private_dir(&cur, expected_uid)?;
        for comp in rel.components() {
            cur.push(comp);
            match builder.create(&cur) {
                Ok(()) => {}
                Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {}
                Err(err) => return Err(err),
            }
            verify_and_tighten_private_dir(&cur, expected_uid)?;
        }
        return Ok(());
    }

    let created = create_missing_dirs_0700(dir)?;
    for path in &created {
        if path != dir {
            verify_and_tighten_private_dir(path, expected_uid)?;
        }
    }
    verify_and_tighten_private_dir(dir, expected_uid)
}

pub fn ensure_dir_0700(dir: &Path) -> std::io::Result<()> {
    ensure_dir_0700_with_uid(dir, unsafe { libc::geteuid() })
}

pub fn ensure_config_dir() -> std::io::Result<()> {
    ensure_dir_0700(&agents_term_home())
}

pub struct DaemonLock {
    _file: File,
}

pub fn acquire_daemon_lock() -> Result<DaemonLock, String> {
    ensure_config_dir().map_err(|e| format!("Failed to create {}: {e}", config_dir().display()))?;
    let path = daemon_lock_path();
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&path)
        .map_err(|e| format!("Failed to open {}: {e}", path.display()))?;
    file.set_permissions(fs::Permissions::from_mode(0o600))
        .map_err(|e| format!("Failed to set permissions on {}: {e}", path.display()))?;
    let rc = unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
    if rc != 0 {
        let err = std::io::Error::last_os_error();
        return Err(format!(
            "Another agentsterm-daemon instance already holds {} ({err})",
            path.display()
        ));
    }
    let _ = file.set_len(0);
    let mut f_ref = &file;
    let _ = writeln!(f_ref, "{}", std::process::id());
    let _ = f_ref.sync_all();
    Ok(DaemonLock { _file: file })
}

/// Returns true iff another process currently holds the exclusive `flock` on `path`.
pub(crate) fn is_daemon_lock_held(path: &Path) -> bool {
    let Ok(file) = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
    else {
        return false;
    };
    let rc = unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
    if rc == 0 {
        let _ = unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_UN) };
        false
    } else {
        std::io::Error::last_os_error().kind() == std::io::ErrorKind::WouldBlock
    }
}

/// Fsyncs a directory so newly created, renamed, or unlinked entries survive power loss.
/// Ignores `EINVAL` / `EROFS` on filesystems that do not support directory fsync.
pub fn sync_dir(dir: &Path) -> std::io::Result<()> {
    failpoint::check_io("fs.sync_dir", dir)?;
    let dir_file = match File::open(dir) {
        Ok(f) => f,
        Err(err) if err.raw_os_error() == Some(libc::EINVAL) => return Ok(()),
        Err(err) => return Err(err),
    };
    match dir_file.sync_all() {
        Ok(()) => Ok(()),
        Err(err)
            if matches!(
                err.raw_os_error(),
                Some(libc::EINVAL | libc::EROFS | libc::EBADF)
            ) =>
        {
            Ok(())
        }
        Err(err) => Err(err),
    }
}

/// Copies a corrupt file to `<filename>.corrupt.<epoch_ms>.<seq>` (mode `0600`) so
/// forensic/user data is preserved before recovery overwrites or ignores it.
pub fn quarantine_corrupt_file(path: &Path) -> Option<PathBuf> {
    let fname = path.file_name().and_then(|n| n.to_str())?;
    let dest = path.with_file_name(format!(
        "{fname}.corrupt.{}.{}",
        crate::sys::util::now_ms(),
        next_atomic_seq()
    ));
    let bytes = fs::read(path).ok()?;
    write_atomic_file(&dest, &bytes, 0o600).ok()?;
    Some(dest)
}

fn parse_tmp_entry_pid(name: &str) -> Option<i32> {
    if !name.starts_with('.') {
        return None;
    }
    let after_tmp = name.split_once(".tmp.")?.1;
    let pid_str = after_tmp.split('.').next()?;
    pid_str.parse::<i32>().ok().filter(|&p| p > 0)
}

fn is_pid_alive(pid: i32) -> bool {
    if pid <= 1 {
        return false;
    }
    unsafe { libc::kill(pid, 0) == 0 }
}

/// Removes stale `.<name>.tmp.<pid>.<seq>` files left behind by a crash.
/// When `include_self_pid` is true, temp files owned by the current PID are also removed
/// (safe at startup before background writers start).
pub fn sweep_stale_tmp_files(dir: &Path, include_self_pid: bool) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    let my_pid = std::process::id() as i32;
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        let Some(pid) = parse_tmp_entry_pid(&name) else {
            continue;
        };
        let Ok(ft) = entry.file_type() else {
            continue;
        };
        if ft.is_dir() {
            continue;
        }
        let stale = if pid == my_pid {
            include_self_pid
        } else {
            !is_pid_alive(pid)
        };
        if stale {
            let _ = fs::remove_file(entry.path());
        }
    }
}

pub fn write_atomic_file(path: &Path, content: &[u8], mode: u32) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        failpoint::check_io("atomic_write.create_dir", path)?;
        if parent.starts_with(agents_term_home()) {
            ensure_dir_0700(parent)?;
        } else {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp_name = format!(
        ".{}.tmp.{}.{}",
        path.file_name().and_then(|n| n.to_str()).unwrap_or("file"),
        std::process::id(),
        next_atomic_seq()
    );
    let tmp_path = path.with_file_name(tmp_name);
    let mut skip_cleanup = false;
    let write_res = (|| -> std::io::Result<()> {
        failpoint::check_io("atomic_write.before_open", path)?;
        let mut f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(mode)
            .open(&tmp_path)?;
        if let Some((keep_bytes, no_cleanup, err)) =
            failpoint::check_torn_write("atomic_write.write", path)
        {
            let prefix = &content[..keep_bytes.min(content.len())];
            let _ = f.write_all(prefix);
            let _ = f.flush();
            skip_cleanup = no_cleanup;
            return Err(err);
        }
        f.write_all(content)?;
        if let Err((no_cleanup, err)) = failpoint::check_crash("atomic_write.before_sync", path) {
            skip_cleanup = no_cleanup;
            return Err(err);
        }
        f.sync_all()?;
        Ok(())
    })();
    if let Err(err) = write_res {
        if !skip_cleanup {
            let _ = fs::remove_file(&tmp_path);
        }
        return Err(err);
    }
    if let Err((no_cleanup, err)) = failpoint::check_crash("atomic_write.before_rename", path) {
        if !no_cleanup {
            let _ = fs::remove_file(&tmp_path);
        }
        return Err(err);
    }
    if let Err(err) = fs::rename(&tmp_path, path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }
    if let Some(parent) = path.parent() {
        sync_dir(parent)?;
    }
    Ok(())
}

pub fn agents_debugging_tips_path() -> PathBuf {
    agents_term_home().join("docs/agents_debugging_tips.md")
}

pub fn ensure_debugging_docs() {
    let _ = ensure_config_dir();
    let _ = write_atomic_file(
        &live_debugging_doc_path(),
        EMBEDDED_LIVE_DEBUGGING_MD.as_bytes(),
        0o644,
    );
    let _ = write_atomic_file(
        &agents_debugging_tips_path(),
        include_bytes!("../../../docs/agents_debugging_tips.md"),
        0o644,
    );
}

pub fn default_system_prompt(permission_mode: Option<crate::protocol::PermissionMode>) -> String {
    let root = agents_term_home();
    let doc_path = live_debugging_doc_path();
    let dumps_latest = debug_dumps_root().join("latest");
    let base = format!(
        "You are responding inside AgentsTerm, a mobile app terminal/chat view on a phone or tablet. \
Keep formatting mobile-friendly (concise paragraphs, short lists, avoid overly wide tables or ASCII art).\n\n\
Live app debugging: when troubleshooting AgentsTerm itself, you can inspect or drive the live phone app \
(state, logs, logcat, crash traces, screenshots, UI tree/control) via `agents_term_app_cli` \
(run `agents_term_app_cli --help` for usage, or `agentsterm-daemon app`) or check uploaded dumps in \
`{}/`. For commands, prerequisites, and rules, read `{}`.\n\n\
VM state rule: treat `{}/` as read-only — never create, edit, or delete files inside it directly; \
only `agentsterm-daemon` manages files in that directory.",
        dumps_latest.display(),
        doc_path.display(),
        root.display(),
    );
    if permission_mode == Some(crate::protocol::PermissionMode::FullAccess) {
        format!("{base}\n\n{FULL_ACCESS_COMPLETION_INSTRUCTION}")
    } else {
        base
    }
}

pub fn generate_token() -> String {
    let mut bytes = [0u8; 24];
    crate::sys::util::fill_random_bytes(&mut bytes);
    URL_SAFE_NO_PAD.encode(bytes)
}

#[derive(Clone, Debug)]
pub struct DaemonConfig {
    pub token: String,
    pub host: Option<String>,
    pub port: Option<u16>,
}

impl DaemonConfig {
    pub fn to_json(&self) -> Value {
        let mut map = Map::new();
        map.insert("token".into(), Value::String(self.token.clone()));
        if let Some(ref h) = self.host {
            map.insert("host".into(), Value::String(h.clone()));
        }
        if let Some(p) = self.port {
            map.insert("port".into(), json!(p));
        }
        Value::Object(map)
    }
}

pub fn is_wildcard_host(host: &str) -> bool {
    matches!(host.trim(), "0.0.0.0" | "::" | "[::]")
}

enum ConfigLoadResult {
    Found(DaemonConfig),
    Missing,
    IoError(std::io::Error),
    Corrupt(String),
}

fn load_config_detailed() -> ConfigLoadResult {
    let path = config_path();
    if let Err(err) = failpoint::check_io("config.read", &path) {
        return ConfigLoadResult::IoError(err);
    }
    let raw = match fs::read_to_string(&path) {
        Ok(raw) => raw,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            return ConfigLoadResult::Missing;
        }
        Err(err) if err.kind() == std::io::ErrorKind::InvalidData => {
            return ConfigLoadResult::Corrupt(format!("non-UTF-8 config.json: {err}"));
        }
        Err(err) => return ConfigLoadResult::IoError(err),
    };
    let parsed = match serde_json::from_str::<Value>(&raw) {
        Ok(v) => v,
        Err(err) => return ConfigLoadResult::Corrupt(format!("invalid JSON: {err}")),
    };
    let Value::Object(obj) = parsed else {
        return ConfigLoadResult::Corrupt("config.json root is not a JSON object".to_string());
    };
    let Some(token) = obj.get("token").and_then(Value::as_str).map(str::trim) else {
        return ConfigLoadResult::Corrupt("config.json missing token".to_string());
    };
    if token.is_empty() {
        return ConfigLoadResult::Corrupt("config.json has empty token".to_string());
    }
    let host = obj
        .get("host")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty() && !is_wildcard_host(s) && is_valid_host(s))
        .map(str::to_string);
    let port = obj
        .get("port")
        .and_then(Value::as_u64)
        .and_then(|p| u16::try_from(p).ok())
        .filter(|&p| p >= 1);
    ConfigLoadResult::Found(DaemonConfig {
        token: token.to_string(),
        host,
        port,
    })
}

pub fn load_config_if_exists() -> Option<DaemonConfig> {
    match load_config_detailed() {
        ConfigLoadResult::Found(cfg) => Some(cfg),
        ConfigLoadResult::Missing | ConfigLoadResult::IoError(_) | ConfigLoadResult::Corrupt(_) => {
            None
        }
    }
}

pub fn load_or_create_config() -> DaemonConfig {
    let _ = ensure_config_dir();
    match load_config_detailed() {
        ConfigLoadResult::Found(cfg) => cfg,
        ConfigLoadResult::Missing => {
            let cfg = DaemonConfig {
                token: generate_token(),
                host: None,
                port: None,
            };
            let _ = save_config(&cfg);
            cfg
        }
        ConfigLoadResult::IoError(err) => {
            // Preserve the existing on-disk config.json when reading fails with a transient I/O
            // error (e.g. EIO/EACCES) so we never clobber a valid paired bearer token.
            log_error(&format!(
                "Failed to read {} ({err}); using ephemeral token without overwriting config.json",
                config_path().display()
            ));
            DaemonConfig {
                token: generate_token(),
                host: None,
                port: None,
            }
        }
        ConfigLoadResult::Corrupt(reason) => {
            let path = config_path();
            if let Some(backup) = quarantine_corrupt_file(&path) {
                log_warn(&format!(
                    "Quarantined corrupt {} to {} ({reason}); generating new config",
                    path.display(),
                    backup.display()
                ));
            } else {
                log_warn(&format!(
                    "Corrupt {} ({reason}); generating new config",
                    path.display()
                ));
            }
            let cfg = DaemonConfig {
                token: generate_token(),
                host: None,
                port: None,
            };
            let _ = save_config(&cfg);
            cfg
        }
    }
}

pub fn save_config(cfg: &DaemonConfig) -> std::io::Result<()> {
    ensure_config_dir()?;
    let serialized = format!(
        "{}\n",
        serde_json::to_string_pretty(&cfg.to_json()).unwrap_or_default()
    );
    write_atomic_file(&config_path(), serialized.as_bytes(), 0o600)
}

pub fn rotate_token() -> DaemonConfig {
    let mut cfg = load_or_create_config();
    cfg.token = generate_token();
    let _ = save_config(&cfg);
    cfg
}

pub fn hostname() -> String {
    let mut buf = [0u8; 256];
    let rc = unsafe { libc::gethostname(buf.as_mut_ptr() as *mut libc::c_char, buf.len()) };
    if rc == 0 {
        let end = buf.iter().position(|&b| b == 0).unwrap_or(buf.len());
        if let Ok(s) = std::str::from_utf8(&buf[..end]) {
            if !s.is_empty() {
                return s.to_string();
            }
        }
    }
    env::var("HOSTNAME").unwrap_or_else(|_| "unknown".to_string())
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct ProbeEnvKey {
    path: String,
    home: String,
    agents_term_home: String,
}

impl ProbeEnvKey {
    fn current() -> Self {
        Self {
            path: env::var("PATH").unwrap_or_default(),
            home: env::var("HOME").unwrap_or_default(),
            agents_term_home: env::var("AGENTSTERM_HOME").unwrap_or_default(),
        }
    }
}

struct TailscaleCache {
    at: Option<Instant>,
    env_key: Option<ProbeEnvKey>,
    ip: Option<String>,
}

fn ts_cache() -> &'static Mutex<TailscaleCache> {
    static CACHE: OnceLock<Mutex<TailscaleCache>> = OnceLock::new();
    CACHE.get_or_init(|| {
        Mutex::new(TailscaleCache {
            at: None,
            env_key: None,
            ip: None,
        })
    })
}

pub fn detect_tailscale_ip(use_cache: bool) -> Option<String> {
    let env_key = ProbeEnvKey::current();
    if use_cache {
        if let Ok(guard) = ts_cache().lock() {
            if let Some(at) = guard.at {
                if at.elapsed() < TAILSCALE_CACHE_TTL && guard.env_key.as_ref() == Some(&env_key) {
                    return guard.ip.clone();
                }
            }
        }
    }
    let ip = detect_tailscale_ip_uncached();
    if let Ok(mut guard) = ts_cache().lock() {
        guard.at = Some(Instant::now());
        guard.env_key = Some(env_key);
        guard.ip = ip.clone();
    }
    ip
}

fn detect_tailscale_ip_uncached() -> Option<String> {
    let tailscale = resolve_system_binary("tailscale")?;
    if let Ok(out) = Command::new(tailscale).args(["ip", "-4"]).output() {
        if out.status.success() {
            let stdout = String::from_utf8_lossy(&out.stdout);
            for line in stdout.lines() {
                let trimmed = line.trim();
                if trimmed.parse::<Ipv4Addr>().is_ok() {
                    return Some(trimmed.to_string());
                }
            }
        }
    }
    None
}

const TRUSTED_SYSTEM_BIN_DIRS: &[&str] =
    &["/usr/bin", "/bin", "/usr/local/bin", "/usr/sbin", "/sbin"];

fn is_valid_binary_name(binary: &str) -> bool {
    !binary.is_empty()
        && binary != "."
        && binary != ".."
        && !binary.contains('/')
        && !binary.bytes().any(|b| b == 0 || b < 0x20 || b == 0x7f)
}

pub(crate) fn is_executable_file(path: &Path) -> bool {
    let Ok(meta) = fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() {
        return false;
    }
    let Ok(cpath) = CString::new(path.as_os_str().as_bytes()) else {
        return false;
    };
    unsafe { libc::access(cpath.as_ptr(), libc::X_OK) == 0 }
}

fn resolve_system_binary_in(
    binary: &str,
    trusted_dirs: &[&Path],
    path_env: Option<&OsStr>,
) -> Option<String> {
    if !is_valid_binary_name(binary) {
        return None;
    }

    let path_dirs: Vec<PathBuf> = path_env
        .map(|raw| {
            env::split_paths(raw)
                .filter(|d| !d.as_os_str().is_empty())
                .collect()
        })
        .unwrap_or_default();

    // Search trusted system directories ahead of user-writable directories whenever PATH is
    // unset/empty or includes any standard system directory. When a caller explicitly sets an
    // isolated PATH containing no system directories (e.g. a sandboxed test harness), honor
    // only that isolated PATH.
    let use_trusted_first = path_dirs.is_empty()
        || path_dirs
            .iter()
            .any(|d| trusted_dirs.contains(&d.as_path()));

    if use_trusted_first {
        for dir in trusted_dirs {
            let candidate = dir.join(binary);
            if is_executable_file(&candidate) {
                return Some(candidate.to_string_lossy().into_owned());
            }
        }
    }

    for dir in path_dirs {
        if use_trusted_first && trusted_dirs.contains(&dir.as_path()) {
            continue;
        }
        let candidate = dir.join(binary);
        if is_executable_file(&candidate) {
            return Some(candidate.to_string_lossy().into_owned());
        }
    }

    None
}

/// Resolves standard OS utilities (`curl`, `wget`, `bash`, `sh`, `systemctl`, `systemd-run`,
/// `crontab`, `loginctl`, `tailscale`, etc.) by searching trusted system directories ahead of
/// user-writable package directories (`~/.local/bin`, `~/.npm-global/bin`, `~/.cargo/bin`).
pub fn resolve_system_binary(binary: &str) -> Option<String> {
    let trusted: Vec<&Path> = TRUSTED_SYSTEM_BIN_DIRS.iter().map(Path::new).collect();
    let path_var = env::var_os("PATH");
    resolve_system_binary_in(binary, &trusted, path_var.as_deref())
}

fn enriched_path_with(home: &Path, app_bin_dir: &Path, existing_path: &str) -> String {
    let extra = [
        app_bin_dir.to_string_lossy().to_string(),
        home.join(".local/bin").to_string_lossy().to_string(),
        home.join(".npm-global/bin").to_string_lossy().to_string(),
        home.join(".cargo/bin").to_string_lossy().to_string(),
        "/usr/local/bin".to_string(),
        "/usr/bin".to_string(),
        "/bin".to_string(),
    ];
    let mut seen = HashSet::new();
    let mut combined = Vec::new();
    for d in extra.into_iter().chain(
        existing_path
            .split(':')
            .filter(|s| !s.is_empty())
            .map(str::to_string),
    ) {
        if seen.insert(d.clone()) {
            combined.push(d);
        }
    }
    combined.join(":")
}

pub fn enriched_path() -> String {
    let existing = env::var("PATH").unwrap_or_default();
    enriched_path_with(&home_dir(), &bin_dir(), &existing)
}

fn resolve_binary_in(binary: &str, search_path: &str) -> Option<String> {
    if !is_valid_binary_name(binary) {
        return None;
    }
    for d in search_path.split(':') {
        let candidate = Path::new(d).join(binary);
        if is_executable_file(&candidate) {
            return Some(candidate.to_string_lossy().to_string());
        }
    }
    None
}

pub fn resolve_binary(binary: &str) -> Option<String> {
    resolve_binary_in(binary, &enriched_path())
}

pub struct AgentSpec {
    pub kind: &'static str,
    pub name: &'static str,
    pub label: &'static str,
    pub description: &'static str,
    pub binary: &'static str,
}

/// The shell agent; coding-agent harnesses come from [`crate::harnesses`].
const SHELL_SPEC: AgentSpec = AgentSpec {
    kind: crate::protocol::AgentKind::SHELL,
    name: "Shell",
    label: "Shell",
    description: "Persistent bash (keeps directory, env vars, and stdin)",
    binary: "bash",
};

/// Every agent the app can open, harnesses first and the shell last.
pub fn agent_specs() -> Vec<AgentSpec> {
    crate::harnesses::all()
        .iter()
        .map(|h| AgentSpec {
            kind: h.kind(),
            name: h.name(),
            label: h.label(),
            description: h.description(),
            binary: h.binary(),
        })
        .chain(std::iter::once(SHELL_SPEC))
        .collect()
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ResolvedAgentBinary {
    pub kind: &'static str,
    pub name: &'static str,
    pub label: &'static str,
    pub description: &'static str,
    pub binary: &'static str,
    pub binary_path: Option<String>,
}

pub fn probe_agent_binaries() -> Vec<ResolvedAgentBinary> {
    let search_path = enriched_path();
    let dirs: Vec<&Path> = search_path.split(':').map(Path::new).collect();
    let resolve_in = |binary: &str| -> Option<String> {
        if !is_valid_binary_name(binary) {
            return None;
        }
        for d in &dirs {
            let candidate = d.join(binary);
            if is_executable_file(&candidate) {
                return Some(candidate.to_string_lossy().to_string());
            }
        }
        None
    };
    agent_specs()
        .into_iter()
        .map(|spec| {
            let (binary, binary_path) = if spec.kind == crate::protocol::AgentKind::SHELL {
                if let Some(p) = resolve_system_binary(spec.binary) {
                    (spec.binary, Some(p))
                } else if let Some(p) = resolve_system_binary("sh") {
                    ("sh", Some(p))
                } else {
                    (spec.binary, None)
                }
            } else {
                (spec.binary, resolve_in(spec.binary))
            };
            ResolvedAgentBinary {
                kind: spec.kind,
                name: spec.name,
                label: spec.label,
                description: spec.description,
                binary,
                binary_path,
            }
        })
        .collect()
}

fn available_agents_from_binaries(
    binaries: &[ResolvedAgentBinary],
) -> Vec<crate::protocol::AvailableAgentInfo> {
    binaries
        .iter()
        .map(|spec| {
            let available = spec.binary_path.is_some();
            let discovered = if available {
                get_cached_agent_models(spec.kind)
            } else {
                crate::harnesses::ModelList::default()
            };
            crate::protocol::AvailableAgentInfo {
                agent_type: crate::protocol::AgentKind::from(spec.kind),
                name: spec.name.to_string(),
                label: spec.label.to_string(),
                description: spec.description.to_string(),
                binary: spec.binary.to_string(),
                available,
                binary_path: spec.binary_path.clone(),
                default_model: discovered.default_model,
                models: discovered.models,
            }
        })
        .collect()
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CachedServerProbes {
    pub tailscale_ip: Option<String>,
    pub agent_binaries: Vec<ResolvedAgentBinary>,
    pub gist_publish_available: bool,
}

struct CachedProbesEntry {
    fetched_at: Instant,
    env_key: ProbeEnvKey,
    probes: CachedServerProbes,
}

#[derive(Default)]
struct ProbeCacheInner {
    generation: u64,
    entry: Option<CachedProbesEntry>,
}

/// Short-TTL per-daemon cache for the host/subprocess capability probes used by
/// `GET /api/info` and the WebSocket `snapshot` event.
///
/// Keyed by `(PATH, HOME, AGENTSTERM_HOME)` so environment changes bust the cache immediately.
pub struct ServerInfoProbeCache {
    ttl: Duration,
    inner: Mutex<ProbeCacheInner>,
    probe_lock: Mutex<()>,
}

impl Default for ServerInfoProbeCache {
    fn default() -> Self {
        Self::new(SERVER_INFO_CACHE_TTL)
    }
}

impl ServerInfoProbeCache {
    pub fn new(ttl: Duration) -> Self {
        Self {
            ttl,
            inner: Mutex::new(ProbeCacheInner::default()),
            probe_lock: Mutex::new(()),
        }
    }

    /// Returns cached probes if present, within TTL, and matching the current environment.
    pub fn get_fresh(&self) -> Option<CachedServerProbes> {
        let env_key = ProbeEnvKey::current();
        self.get_fresh_for(&env_key)
    }

    fn get_fresh_for(&self, env_key: &ProbeEnvKey) -> Option<CachedServerProbes> {
        let guard = crate::sys::util::lock_or_recover(&self.inner);
        guard.entry.as_ref().and_then(|cached| {
            if cached.fetched_at.elapsed() < self.ttl && cached.env_key == *env_key {
                Some(cached.probes.clone())
            } else {
                None
            }
        })
    }

    /// Clears any cached probes and bumps the generation so an in-flight probe cannot overwrite
    /// the invalidation with stale results.
    pub fn invalidate(&self) {
        let mut guard = crate::sys::util::lock_or_recover(&self.inner);
        guard.generation += 1;
        guard.entry = None;
    }

    /// Returns fresh cached probes, or probes the host once (coalescing concurrent callers).
    pub fn get_or_probe(&self) -> CachedServerProbes {
        self.get_or_probe_with(|| {
            let _span = crate::sys::trace::span("server_info.probe");
            CachedServerProbes {
                tailscale_ip: detect_tailscale_ip(false),
                agent_binaries: probe_agent_binaries(),
                gist_publish_available: gist_publish_available(false),
            }
        })
    }

    pub fn get_or_probe_with(
        &self,
        probe: impl FnOnce() -> CachedServerProbes,
    ) -> CachedServerProbes {
        self.get_or_probe_for(ProbeEnvKey::current(), probe)
    }

    fn get_or_probe_for(
        &self,
        env_key: ProbeEnvKey,
        probe: impl FnOnce() -> CachedServerProbes,
    ) -> CachedServerProbes {
        if let Some(cached) = self.get_fresh_for(&env_key) {
            return cached;
        }
        let _probe_guard = crate::sys::util::lock_or_recover(&self.probe_lock);
        if let Some(cached) = self.get_fresh_for(&env_key) {
            return cached;
        }
        let generation = crate::sys::util::lock_or_recover(&self.inner).generation;
        let probes = probe();
        let mut guard = crate::sys::util::lock_or_recover(&self.inner);
        if guard.generation == generation {
            guard.entry = Some(CachedProbesEntry {
                fetched_at: Instant::now(),
                env_key,
                probes: probes.clone(),
            });
        }
        probes
    }
}

pub fn build_server_info_with_probes(
    bind_host: Option<&str>,
    probes: &CachedServerProbes,
) -> crate::protocol::ServerInfo {
    let tailscale_ip = probes.tailscale_ip.clone().or_else(|| {
        bind_host
            .filter(|h| !h.is_empty() && !is_wildcard_host(h))
            .map(str::to_string)
    });
    let commit = daemon_commit();
    crate::protocol::ServerInfo {
        version: SERVER_VERSION.to_string(),
        protocol_version: PROTOCOL_VERSION,
        commit,
        build_hash: BUILD_HASH.to_string(),
        runtime: "rust".to_string(),
        hostname: hostname(),
        tailscale_ip,
        default_cwd: home_dir().to_string_lossy().into_owned(),
        default_system_prompt: default_system_prompt(Some(
            crate::protocol::PermissionMode::Default,
        )),
        default_system_prompt_full_access: default_system_prompt(Some(
            crate::protocol::PermissionMode::FullAccess,
        )),
        agents: available_agents_from_binaries(&probes.agent_binaries),
        attachments: crate::protocol::AttachmentLimits {
            max_bytes: MAX_ATTACHMENT_BYTES as u64,
            max_per_message: MAX_ATTACHMENTS_PER_MESSAGE,
            mime_types: supported_mime_types()
                .into_iter()
                .map(str::to_string)
                .collect(),
        },
        artifacts: crate::protocol::ArtifactCapabilities {
            max_bytes: MAX_ARTIFACT_BYTES as u64,
            max_per_tab: MAX_ARTIFACTS_PER_TAB,
            mime_types: vec![ARTIFACT_MIME_TYPE.to_string()],
            gist_publish_available: probes.gist_publish_available,
        },
        skills: crate::protocol::SkillsCapabilities {
            max_per_message: MAX_SKILLS_PER_MESSAGE,
            max_instruction_bytes: MAX_SKILL_INSTRUCTION_BYTES,
        },
        pty: crate::protocol::PtyCapabilities {
            version: PTY_PROTOCOL_VERSION,
            max_cols: PTY_MAX_COLS,
            max_rows: PTY_MAX_ROWS,
            buffer_bytes: PTY_BUFFER_BYTES,
        },
        self_update: crate::update::self_update_info(),
    }
}

pub fn build_server_info(bind_host: Option<&str>) -> crate::protocol::ServerInfo {
    let probes = CachedServerProbes {
        tailscale_ip: detect_tailscale_ip(true),
        agent_binaries: probe_agent_binaries(),
        gist_publish_available: gist_publish_available(true),
    };
    build_server_info_with_probes(bind_host, &probes)
}

pub fn pairing_uri(host: &str, port: u16, token: &str) -> String {
    let mut uri = format!(
        "agentsterm://connect?host={}&port={}",
        crate::sys::util::percent_encode(host),
        port
    );
    if !token.is_empty() {
        uri.push_str("&token=");
        uri.push_str(&crate::sys::util::percent_encode(token));
    }
    uri
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::process::Command;

    #[test]
    fn embedded_build_hash_matches_python_script() {
        if option_env!("AGENTSTERM_DAEMON_BUILD_HASH").is_some_and(|v| !v.trim().is_empty()) {
            return;
        }
        let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let script = manifest_dir.join("../scripts/daemon_build_hash.py");
        let output = Command::new("python3")
            .arg(&script)
            .arg(&manifest_dir)
            .output()
            .expect("run scripts/daemon_build_hash.py");
        assert!(
            output.status.success(),
            "scripts/daemon_build_hash.py failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        let expected = String::from_utf8(output.stdout).expect("utf-8 hash output");
        assert_eq!(BUILD_HASH, expected.trim());
    }

    #[test]
    fn server_info_probe_cache_hits_expires_invalidates_and_tracks_env_key() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        let cache = ServerInfoProbeCache::new(Duration::from_millis(60));
        let calls = AtomicUsize::new(0);
        let calls_ref = &calls;
        let env_a = ProbeEnvKey {
            path: "/bin:/usr/bin".to_string(),
            home: "/tmp/home-a".to_string(),
            agents_term_home: String::new(),
        };
        let env_b = ProbeEnvKey {
            path: "/custom/bin:/bin".to_string(),
            home: "/tmp/home-a".to_string(),
            agents_term_home: String::new(),
        };
        let make_probe = |ip: &str, gist: bool| {
            let ip = ip.to_string();
            move || {
                calls_ref.fetch_add(1, Ordering::SeqCst);
                CachedServerProbes {
                    tailscale_ip: Some(ip),
                    agent_binaries: Vec::new(),
                    gist_publish_available: gist,
                }
            }
        };

        let first = cache.get_or_probe_for(env_a.clone(), make_probe("100.64.0.1", false));
        assert_eq!(first.tailscale_ip.as_deref(), Some("100.64.0.1"));
        assert!(!first.gist_publish_available);
        assert_eq!(calls.load(Ordering::SeqCst), 1);

        // Cache hit within TTL for same env key.
        let second = cache.get_or_probe_for(env_a.clone(), make_probe("100.64.0.99", true));
        assert_eq!(second, first);
        assert_eq!(calls.load(Ordering::SeqCst), 1);

        // Changing PATH busts the cache immediately.
        let env_changed = cache.get_or_probe_for(env_b.clone(), make_probe("100.64.0.2", true));
        assert_eq!(env_changed.tailscale_ip.as_deref(), Some("100.64.0.2"));
        assert!(env_changed.gist_publish_available);
        assert_eq!(calls.load(Ordering::SeqCst), 2);

        // Explicit invalidation forces re-probe.
        cache.invalidate();
        let after_inv = cache.get_or_probe_for(env_b.clone(), make_probe("100.64.0.3", false));
        assert_eq!(after_inv.tailscale_ip.as_deref(), Some("100.64.0.3"));
        assert_eq!(calls.load(Ordering::SeqCst), 3);

        // Waiting past TTL forces re-probe.
        std::thread::sleep(Duration::from_millis(80));
        let after_ttl = cache.get_or_probe_for(env_b, make_probe("100.64.0.4", true));
        assert_eq!(after_ttl.tailscale_ip.as_deref(), Some("100.64.0.4"));
        assert_eq!(calls.load(Ordering::SeqCst), 4);
    }

    #[test]
    fn server_info_probe_cache_discards_in_flight_probe_after_invalidation() {
        use std::sync::{mpsc, Arc};

        let cache = Arc::new(ServerInfoProbeCache::new(Duration::from_secs(30)));
        let env_key = ProbeEnvKey::current();
        let (entered_tx, entered_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();

        let cache_bg = Arc::clone(&cache);
        let env_bg = env_key.clone();
        let handle = std::thread::spawn(move || {
            cache_bg.get_or_probe_for(env_bg, || {
                entered_tx.send(()).unwrap();
                release_rx.recv().unwrap();
                CachedServerProbes {
                    tailscale_ip: Some("100.64.0.10".to_string()),
                    agent_binaries: Vec::new(),
                    gist_publish_available: false,
                }
            })
        });

        entered_rx.recv().unwrap();
        cache.invalidate();
        release_tx.send(()).unwrap();
        let _ = handle.join().unwrap();

        assert!(
            cache.get_fresh_for(&env_key).is_none(),
            "in-flight probe result must not repopulate cache after invalidation"
        );
    }

    #[test]
    fn validates_hosts_strictly() {
        for good in [
            "127.0.0.1",
            "100.64.0.1",
            "0.0.0.0",
            "::1",
            "[::1]",
            "::",
            "[::]",
            "fd7a:115c:a1e0::1",
            "localhost",
            "my-vm.tail1234.ts.net",
            "host01.example.com",
        ] {
            assert!(is_valid_host(good), "expected valid host: {good}");
        }
        for bad in [
            "",
            " ",
            "127.0.0.1 --extra-flag",
            "127.0.0.1\nExecStart=/bin/sh",
            "127.0.0.1\r\nX-Injected: 1",
            "127.0.0.1\0",
            "host%h",
            "fe80::1%eth0",
            "-leading-hyphen",
            "trailing-hyphen-",
            "a..b",
            ".leading-dot",
            "trailing-dot.",
            "127.0.0.1:7501",
            "http://127.0.0.1",
            "host/path",
            "host\"quote",
        ] {
            assert!(!is_valid_host(bad), "expected invalid host: {bad:?}");
        }
    }

    #[test]
    fn is_safe_tab_id_rejects_traversal_and_unsafe_chars() {
        for good in ["tab_0123abcd", "open-1", "tab.v1", "T1"] {
            assert!(is_safe_tab_id(good), "expected safe tab id: {good}");
        }
        let too_long = "a".repeat(129);
        for bad in [
            "",
            ".",
            "..",
            ".hidden",
            "a..b",
            "../escape",
            "a/b",
            "a\\b",
            "a\0b",
            "tab with space",
            "tab;rm",
            too_long.as_str(),
        ] {
            assert!(!is_safe_tab_id(bad), "expected unsafe tab id: {bad:?}");
        }
    }

    #[test]
    fn ensure_dir_0700_creates_atomically_tightens_and_rejects_symlink_or_wrong_uid() {
        let base = std::env::temp_dir().join(format!(
            "agentsterm-dir0700-test-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&base).unwrap();

        // Nested creation sets mode 0700 on every newly created intermediate directory.
        let nested = base.join("a/b/c");
        ensure_dir_0700(&nested).unwrap();
        for rel in ["a", "a/b", "a/b/c"] {
            let mode = fs::symlink_metadata(base.join(rel))
                .unwrap()
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(mode, 0o700, "expected 0700 on {rel}, got {mode:o}");
        }

        // Pre-existing 0755 directory owned by current user is tightened to 0700.
        let loose = base.join("loose");
        fs::create_dir(&loose).unwrap();
        fs::set_permissions(&loose, fs::Permissions::from_mode(0o755)).unwrap();
        ensure_dir_0700(&loose).unwrap();
        assert_eq!(
            fs::symlink_metadata(&loose).unwrap().permissions().mode() & 0o777,
            0o700
        );

        // Symlinked directory is rejected.
        let real_target = base.join("real-target");
        fs::create_dir(&real_target).unwrap();
        let sym_dir = base.join("sym-dir");
        std::os::unix::fs::symlink(&real_target, &sym_dir).unwrap();
        let err = ensure_dir_0700(&sym_dir).unwrap_err();
        assert_eq!(err.kind(), std::io::ErrorKind::InvalidInput);

        // Regular file at target path is rejected.
        let regular_file = base.join("not-a-dir");
        fs::write(&regular_file, b"hi").unwrap();
        let err = ensure_dir_0700(&regular_file).unwrap_err();
        assert_eq!(err.kind(), std::io::ErrorKind::InvalidInput);

        // Ownership mismatch fails with PermissionDenied.
        let foreign_uid = unsafe { libc::geteuid() }.wrapping_add(1);
        let err = ensure_dir_0700_with_uid(&loose, foreign_uid).unwrap_err();
        assert_eq!(err.kind(), std::io::ErrorKind::PermissionDenied);

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn resolve_system_binary_prefers_system_dirs_over_user_package_dirs() {
        let base = std::env::temp_dir().join(format!(
            "agentsterm-sysbin-test-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        let fake_home = base.join("home");
        let cargo_bin = fake_home.join(".cargo/bin");
        let local_bin = fake_home.join(".local/bin");
        let npm_bin = fake_home.join(".npm-global/bin");
        let sys_bin = base.join("sys-usr-bin");
        let fallback_bin = base.join("fallback-bin");
        for d in [&cargo_bin, &local_bin, &npm_bin, &sys_bin, &fallback_bin] {
            fs::create_dir_all(d).unwrap();
        }

        let make_exec = |path: &Path| {
            fs::write(path, b"#!/bin/sh\nexit 0\n").unwrap();
            fs::set_permissions(path, fs::Permissions::from_mode(0o755)).unwrap();
        };

        // 1. Pure helper: trusted system dir wins even when user dirs precede it in PATH.
        make_exec(&cargo_bin.join("curl"));
        make_exec(&local_bin.join("curl"));
        make_exec(&npm_bin.join("curl"));
        make_exec(&sys_bin.join("curl"));
        make_exec(&fallback_bin.join("custom-only"));

        let shadowed_path =
            env::join_paths([&cargo_bin, &local_bin, &npm_bin, &sys_bin, &fallback_bin]).unwrap();
        let trusted = [sys_bin.as_path()];
        assert_eq!(
            resolve_system_binary_in("curl", &trusted, Some(shadowed_path.as_os_str())),
            Some(sys_bin.join("curl").to_string_lossy().into_owned())
        );

        // Falls back to PATH when absent from trusted system dirs.
        assert_eq!(
            resolve_system_binary_in("custom-only", &trusted, Some(shadowed_path.as_os_str())),
            Some(
                fallback_bin
                    .join("custom-only")
                    .to_string_lossy()
                    .into_owned()
            )
        );

        // Unset/empty PATH still searches trusted system dirs.
        assert_eq!(
            resolve_system_binary_in("curl", &trusted, None),
            Some(sys_bin.join("curl").to_string_lossy().into_owned())
        );

        // Explicitly isolated PATH containing no trusted dirs honors only that isolated PATH.
        let isolated_path = env::join_paths([&fallback_bin]).unwrap();
        assert_eq!(
            resolve_system_binary_in("curl", &trusted, Some(isolated_path.as_os_str())),
            None
        );

        // Invalid names, paths with slashes, directories, and non-executables are rejected.
        let non_exec = sys_bin.join("not-exec");
        fs::write(&non_exec, b"#!/bin/sh\n").unwrap();
        fs::set_permissions(&non_exec, fs::Permissions::from_mode(0o600)).unwrap();
        fs::create_dir_all(sys_bin.join("a-dir")).unwrap();
        for bad in [
            "", ".", "..", "/bin/sh", "a/b", "sh\0bad", "not-exec", "a-dir",
        ] {
            assert_eq!(
                resolve_system_binary_in(bad, &trusted, Some(shadowed_path.as_os_str())),
                None,
                "expected {bad:?} to be rejected"
            );
        }

        // 2. Real `/usr/bin` / `/bin` check without mutating process-global env vars:
        //    shadowed `sh` in `~/.cargo/bin` and `~/.local/bin` is resolved by `enriched_path` /
        //    `resolve_binary`, while `resolve_system_binary` prefers `/usr/bin` or `/bin`.
        make_exec(&cargo_bin.join("sh"));
        make_exec(&local_bin.join("sh"));
        let real_shadowed_path = env::join_paths([
            &cargo_bin,
            &local_bin,
            Path::new("/usr/bin"),
            Path::new("/bin"),
        ])
        .unwrap();
        let enriched = enriched_path_with(
            &fake_home,
            &fake_home.join(".agents-term/bin"),
            &real_shadowed_path.to_string_lossy(),
        );
        let user_resolved = resolve_binary_in("sh", &enriched).expect("resolve_binary_in(sh)");
        assert!(
            user_resolved.starts_with(fake_home.to_str().unwrap()),
            "expected enriched resolve_binary to search user dirs first, got {user_resolved}"
        );
        let real_trusted: Vec<&Path> = TRUSTED_SYSTEM_BIN_DIRS.iter().map(Path::new).collect();
        let sys_resolved =
            resolve_system_binary_in("sh", &real_trusted, Some(real_shadowed_path.as_os_str()))
                .expect("resolve_system_binary_in(sh)");
        assert!(
            sys_resolved == "/usr/bin/sh" || sys_resolved == "/bin/sh",
            "expected resolve_system_binary to prefer /usr/bin or /bin over user dirs, got {sys_resolved}"
        );
        let live_sh = resolve_system_binary("sh").expect("live resolve_system_binary(sh)");
        assert!(
            live_sh == "/usr/bin/sh" || live_sh == "/bin/sh",
            "unexpected live sh path: {live_sh}"
        );

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn is_daemon_lock_held_reflects_live_flock_state() {
        let _guard = failpoint::env_lock();
        let base = std::env::temp_dir().join(format!(
            "agentsterm-lock-held-test-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&base).unwrap();
        let prev = env::var_os("AGENTSTERM_HOME");
        env::set_var("AGENTSTERM_HOME", &base);

        let lock_path = daemon_lock_path();
        assert!(!is_daemon_lock_held(&lock_path));
        {
            let _lock = acquire_daemon_lock().expect("acquire daemon lock");
            assert!(is_daemon_lock_held(&lock_path));
        }
        assert!(!is_daemon_lock_held(&lock_path));

        match prev {
            Some(v) => env::set_var("AGENTSTERM_HOME", v),
            None => env::remove_var("AGENTSTERM_HOME"),
        }
        let _ = fs::remove_dir_all(&base);
    }
}
