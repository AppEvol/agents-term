use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use rand::RngCore;
use serde_json::{json, Map, Value};
use std::collections::HashSet;
use std::env;
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::net::Ipv4Addr;
use std::os::fd::AsRawFd;
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use crate::artifacts::{
    gist_publish_available, ARTIFACT_MIME_TYPE, MAX_ARTIFACTS_PER_TAB, MAX_ARTIFACT_BYTES,
};
use crate::attachments::{supported_mime_types, MAX_ATTACHMENTS_PER_MESSAGE, MAX_ATTACHMENT_BYTES};
use crate::models::get_cached_agent_models;
use crate::pty::{PTY_BUFFER_BYTES, PTY_MAX_COLS, PTY_MAX_ROWS, PTY_PROTOCOL_VERSION};
use crate::skills::{MAX_SKILLS_PER_MESSAGE, MAX_SKILL_INSTRUCTION_BYTES};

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
pub const EMBEDDED_LIVE_DEBUGGING_MD: &str = include_str!("../../docs/live-debugging.md");

const TAILSCALE_CACHE_TTL: Duration = Duration::from_secs(30);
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
        && tab_id != "."
        && tab_id != ".."
        && !tab_id.contains('/')
        && !tab_id.contains('\\')
        && !tab_id.contains('\0')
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

pub fn ensure_dir_0700(dir: &Path) -> std::io::Result<()> {
    fs::create_dir_all(dir)?;
    let _ = fs::set_permissions(dir, fs::Permissions::from_mode(0o700));
    Ok(())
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
        .open(&path)
        .map_err(|e| format!("Failed to open {}: {e}", path.display()))?;
    let _ = fs::set_permissions(&path, fs::Permissions::from_mode(0o600));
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

pub fn write_atomic_file(path: &Path, content: &[u8], mode: u32) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp_name = format!(
        ".{}.tmp.{}.{}",
        path.file_name().and_then(|n| n.to_str()).unwrap_or("file"),
        std::process::id(),
        next_atomic_seq()
    );
    let tmp_path = path.with_file_name(tmp_name);
    let write_res = (|| -> std::io::Result<()> {
        let mut f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(mode)
            .open(&tmp_path)?;
        f.write_all(content)?;
        f.sync_all()?;
        Ok(())
    })();
    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }
    if let Err(err) = fs::rename(&tmp_path, path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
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
        include_bytes!("../../docs/agents_debugging_tips.md"),
        0o644,
    );
}

pub fn default_system_prompt(permission_mode: Option<&str>) -> String {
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
    if permission_mode == Some("full-access") {
        format!("{base}\n\n{FULL_ACCESS_COMPLETION_INSTRUCTION}")
    } else {
        base
    }
}

pub fn generate_token() -> String {
    let mut bytes = [0u8; 24];
    rand::thread_rng().fill_bytes(&mut bytes);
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

pub fn load_config_if_exists() -> Option<DaemonConfig> {
    let path = config_path();
    let raw = fs::read_to_string(&path).ok()?;
    let Value::Object(obj) = serde_json::from_str::<Value>(&raw).ok()? else {
        return None;
    };
    let token = obj.get("token").and_then(Value::as_str).map(str::trim)?;
    if token.is_empty() {
        return None;
    }
    let host = obj
        .get("host")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty() && !is_wildcard_host(s))
        .map(str::to_string);
    let port = obj
        .get("port")
        .and_then(Value::as_u64)
        .and_then(|p| u16::try_from(p).ok())
        .filter(|&p| p >= 1);
    Some(DaemonConfig {
        token: token.to_string(),
        host,
        port,
    })
}

pub fn load_or_create_config() -> DaemonConfig {
    let _ = ensure_config_dir();
    if let Some(cfg) = load_config_if_exists() {
        return cfg;
    }
    let cfg = DaemonConfig {
        token: generate_token(),
        host: None,
        port: None,
    };
    let _ = save_config(&cfg);
    cfg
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

struct TailscaleCache {
    at: Option<Instant>,
    ip: Option<String>,
}

fn ts_cache() -> &'static Mutex<TailscaleCache> {
    static CACHE: OnceLock<Mutex<TailscaleCache>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(TailscaleCache { at: None, ip: None }))
}

pub fn detect_tailscale_ip(use_cache: bool) -> Option<String> {
    if use_cache {
        if let Ok(guard) = ts_cache().lock() {
            if let Some(at) = guard.at {
                if at.elapsed() < TAILSCALE_CACHE_TTL {
                    return guard.ip.clone();
                }
            }
        }
    }
    let ip = detect_tailscale_ip_uncached();
    if let Ok(mut guard) = ts_cache().lock() {
        guard.at = Some(Instant::now());
        guard.ip = ip.clone();
    }
    ip
}

fn detect_tailscale_ip_uncached() -> Option<String> {
    if let Ok(out) = Command::new("tailscale").args(["ip", "-4"]).output() {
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

pub fn enriched_path() -> String {
    let home = home_dir();
    let extra = [
        bin_dir().to_string_lossy().to_string(),
        home.join(".local/bin").to_string_lossy().to_string(),
        home.join(".npm-global/bin").to_string_lossy().to_string(),
        home.join(".cargo/bin").to_string_lossy().to_string(),
        "/usr/local/bin".to_string(),
        "/usr/bin".to_string(),
        "/bin".to_string(),
    ];
    let existing = env::var("PATH").unwrap_or_default();
    let mut seen = HashSet::new();
    let mut combined = Vec::new();
    for d in extra.into_iter().chain(
        existing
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

pub fn resolve_binary(binary: &str) -> Option<String> {
    for d in enriched_path().split(':') {
        let candidate = Path::new(d).join(binary);
        if let Ok(meta) = fs::metadata(&candidate) {
            if meta.is_file() && (meta.permissions().mode() & 0o111 != 0) {
                return Some(candidate.to_string_lossy().to_string());
            }
        }
    }
    None
}

pub struct AgentSpec {
    pub kind: &'static str,
    pub name: &'static str,
    pub description: &'static str,
    pub binary: &'static str,
}

/// The shell agent; coding-agent harnesses come from [`crate::harnesses`].
const SHELL_SPEC: AgentSpec = AgentSpec {
    kind: "shell",
    name: "Shell",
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
            description: h.description(),
            binary: h.binary(),
        })
        .chain(std::iter::once(SHELL_SPEC))
        .collect()
}

pub fn detect_available_agents() -> Vec<crate::protocol::AvailableAgentInfo> {
    agent_specs()
        .iter()
        .map(|spec| {
            let (binary, binary_path) = if spec.kind == "shell" {
                if let Some(p) = resolve_binary(spec.binary) {
                    (spec.binary, Some(p))
                } else if let Some(p) = resolve_binary("sh") {
                    ("sh", Some(p))
                } else {
                    (spec.binary, None)
                }
            } else {
                (spec.binary, resolve_binary(spec.binary))
            };
            let available = binary_path.is_some();
            let discovered = if available {
                get_cached_agent_models(spec.kind)
            } else {
                crate::harnesses::ModelList::default()
            };
            crate::protocol::AvailableAgentInfo {
                agent_type: spec.kind.to_string(),
                name: spec.name.to_string(),
                description: spec.description.to_string(),
                binary: binary.to_string(),
                available,
                binary_path,
                default_model: discovered.default_model,
                models: discovered.models,
            }
        })
        .collect()
}

pub fn build_server_info(bind_host: Option<&str>) -> crate::protocol::ServerInfo {
    let tailscale_ip = detect_tailscale_ip(true).or_else(|| {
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
        default_system_prompt: default_system_prompt(Some("default")),
        default_system_prompt_full_access: default_system_prompt(Some("full-access")),
        agents: detect_available_agents(),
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
            gist_publish_available: gist_publish_available(true),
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

pub fn pairing_uri(host: &str, port: u16, token: &str) -> String {
    let mut uri = format!(
        "agentsterm://connect?host={}&port={}",
        urlencoding::encode(host),
        port
    );
    if !token.is_empty() {
        uri.push_str("&token=");
        uri.push_str(&urlencoding::encode(token));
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
        let script = manifest_dir.join("../scripts/daemon-build-hash.py");
        let output = Command::new("python3")
            .arg(&script)
            .arg(&manifest_dir)
            .output()
            .expect("run scripts/daemon-build-hash.py");
        assert!(
            output.status.success(),
            "scripts/daemon-build-hash.py failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        let expected = String::from_utf8(output.stdout).expect("utf-8 hash output");
        assert_eq!(BUILD_HASH, expected.trim());
    }
}
