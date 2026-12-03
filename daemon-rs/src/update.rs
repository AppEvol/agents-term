//! Self-update, backup, automatic rollback watchdog, and breakglass revert for `agentsterm-daemon`.

use base64::Engine;
use ed25519_dalek::{Signature, VerifyingKey};
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::env;
use std::fs::{self, File, OpenOptions};
use std::io::Read;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use crate::config::{
    agents_term_home, bin_dir, daemon_commit, daemon_lock_path, daemon_log_path, daemon_pid_path,
    detect_tailscale_ip, ensure_config_dir, installed_daemon_path, load_or_create_config,
    next_atomic_seq, prev_daemon_path, staged_daemon_path, sweep_stale_tmp_files, sync_dir,
    tmp_dir, update_last_error_path, update_pending_path, update_prev_meta_path, write_atomic_file,
    BUILD_HASH, SERVER_VERSION,
};
use crate::failpoint;
use crate::install::{
    cmd_exists, ensure_app_cli_symlinks, env_is_one, kill_pid_gracefully, probe_info,
    spawn_detached_daemon, UNIT_NAME,
};
use crate::log::{log_error, log_info, log_warn};
use crate::protocol::{DaemonSelfUpdateInfo, DaemonUpdateStatus, WsServerEvent};
use crate::runner::AgentRunner;
use crate::util::{lock_or_recover, now_ms};

const DEFAULT_GITHUB_RELEASES_BASE: &str = "https://github.com/AppEvol/agents-term/releases";
const DEFAULT_ROLLBACK_WATCH_TIMEOUT_SECS: u64 = 15;
const VERIFY_BINARY_TIMEOUT: Duration = Duration::from_secs(10);
const DOWNLOAD_MAX_TIMEOUT: Duration = Duration::from_secs(180);
const WGET_IO_TIMEOUT_SECS: &str = "30";
const COMMAND_CAPTURE_MAX_BYTES: u64 = 256 * 1024;
const RESTART_FLUSH_DELAY: Duration = Duration::from_millis(150);
const ALLOW_INSECURE_HTTP_ENV: &str = "AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE";
const TEST_SIGNING_PUBKEY_ENV: &str = "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY";
const RELEASE_SIGNING_PUBKEY_PEM: &str = include_str!("release_signing.pub");
const RELEASE_SIGNATURE_DOMAIN_PREFIX: &[u8] = b"agentsterm-release-sha256-v1\n";
/// RFC 8410 DER SubjectPublicKeyInfo prefix for an Ed25519 public key (12 bytes + 32 raw bytes).
const ED25519_SPKI_PREFIX: [u8; 12] = [
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
];

/// Describes an in-place `execv()` restart to perform after graceful server shutdown.
#[derive(Clone, Debug)]
pub struct RestartPlan {
    pub binary_path: PathBuf,
    pub serve_args: Vec<String>,
}

impl RestartPlan {
    pub fn exec(self) -> Result<(), String> {
        let err = Command::new(&self.binary_path)
            .args(&self.serve_args)
            .env_remove("AGENTSTERM_DAEMON_COMMIT")
            .exec();
        Err(format!(
            "Failed to execv {}: {err}",
            self.binary_path.display()
        ))
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PrevMeta {
    build_hash: String,
    version: String,
    saved_at: i64,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PendingUpdate {
    target_hash: String,
    previous_hash: Option<String>,
    started_at: i64,
    attempts: u32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct LastUpdateError {
    error: String,
    target_hash: Option<String>,
    recorded_at: i64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WhenBusy {
    Defer,
    Reject,
    Force,
}

impl WhenBusy {
    pub fn parse(raw: Option<&str>) -> Result<Self, String> {
        match raw.map(str::trim).filter(|s| !s.is_empty()) {
            None | Some("defer") => Ok(Self::Defer),
            Some("reject") => Ok(Self::Reject),
            Some("force") => Ok(Self::Force),
            Some(other) => Err(format!(
                "Invalid whenBusy value '{other}': expected 'defer', 'reject', or 'force'"
            )),
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Defer => "defer",
            Self::Reject => "reject",
            Self::Force => "force",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum UpdatePhase {
    Idle,
    Checking,
    Downloading,
    Verifying,
    PendingRestart,
    Restarting,
    UpToDate,
    Error,
}

impl UpdatePhase {
    fn as_str(self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Checking => "checking",
            Self::Downloading => "downloading",
            Self::Verifying => "verifying",
            Self::PendingRestart => "pending_restart",
            Self::Restarting => "restarting",
            Self::UpToDate => "up_to_date",
            Self::Error => "error",
        }
    }

    fn is_in_flight(self) -> bool {
        matches!(
            self,
            Self::Checking | Self::Downloading | Self::Verifying | Self::Restarting
        )
    }
}

#[derive(Clone, Debug, thiserror::Error)]
#[error("{message}")]
pub struct ApiError {
    pub http_status: u16,
    pub code: &'static str,
    pub message: String,
    pub extra: Option<Value>,
}

impl ApiError {
    fn new(http_status: u16, code: &'static str, message: impl Into<String>) -> Self {
        Self {
            http_status,
            code,
            message: message.into(),
            extra: None,
        }
    }

    fn with_extra(mut self, extra: Value) -> Self {
        self.extra = Some(extra);
        self
    }

    pub fn to_json(&self) -> Value {
        let mut obj = serde_json::Map::new();
        obj.insert("error".into(), json!(self.message));
        obj.insert("code".into(), json!(self.code));
        if let Some(Value::Object(extra_map)) = &self.extra {
            for (k, v) in extra_map {
                obj.insert(k.clone(), v.clone());
            }
        }
        Value::Object(obj)
    }
}

pub struct StagedBinary {
    pub staged_path: PathBuf,
    pub build_hash: String,
    #[allow(dead_code)]
    pub sha256: String,
}

struct TempDirGuard(PathBuf);

impl Drop for TempDirGuard {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn version_tag_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^v[0-9]+\.[0-9]+\.[0-9]+-[0-9a-f]{7,40}(-preview)?$").unwrap())
}

pub fn validate_version_tag(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed == "latest" {
        return Ok("latest".to_string());
    }
    if version_tag_re().is_match(trimmed) {
        return Ok(trimmed.to_string());
    }
    Err(format!(
        "Invalid release version tag '{trimmed}': expected 'latest' or 'v<major>.<minor>.<run>-<sha>[-preview]'"
    ))
}

pub fn validate_build_hash(raw: &str) -> Result<String, String> {
    let normalized = raw.trim().to_ascii_lowercase();
    if normalized.len() == 40 && normalized.bytes().all(|b| b.is_ascii_hexdigit()) {
        Ok(normalized)
    } else {
        Err(format!(
            "Invalid build hash '{}': expected a 40-character hex SHA-1 hash",
            raw.trim()
        ))
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReleaseUrls {
    pub asset: &'static str,
    pub bin_url: String,
    pub sha_url: String,
    pub sig_url: String,
    pub is_custom_loopback_http: bool,
}

#[cfg(test)]
pub fn parse_sha256_file(raw: &str) -> Result<String, String> {
    parse_sha256_file_for_asset(raw, None)
}

pub fn parse_sha256_file_for_asset(
    raw: &str,
    expected_asset: Option<&str>,
) -> Result<String, String> {
    let mut non_empty = raw.lines().map(str::trim).filter(|l| !l.is_empty());
    let first_line = non_empty
        .next()
        .ok_or_else(|| "Checksum file is empty".to_string())?;
    if non_empty.next().is_some() {
        return Err("Checksum file must contain a single entry".to_string());
    }
    let mut parts = first_line.split_whitespace();
    let token = parts
        .next()
        .ok_or_else(|| "Checksum file is empty".to_string())?
        .to_ascii_lowercase();
    if token.len() != 64 || !token.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(format!("Invalid SHA-256 checksum format: '{token}'"));
    }
    if let Some(asset) = expected_asset {
        let listed_name = parts
            .next()
            .map(|name| name.trim_start_matches('*'))
            .ok_or_else(|| format!("Checksum file is missing expected asset filename '{asset}'"))?;
        if parts.next().is_some() {
            return Err("Checksum file contains unexpected extra fields".to_string());
        }
        if listed_name != asset {
            return Err(format!(
                "Checksum file asset '{listed_name}' does not match expected asset '{asset}'"
            ));
        }
    }
    Ok(token)
}

fn is_valid_loopback_authority(authority: &str) -> bool {
    if authority.is_empty()
        || authority.contains('@')
        || authority.contains('?')
        || authority.contains('#')
    {
        return false;
    }
    if let Some(rest) = authority.strip_prefix("[::1]") {
        if rest.is_empty() {
            return true;
        }
        return rest
            .strip_prefix(':')
            .and_then(|p| p.parse::<u16>().ok())
            .is_some_and(|p| p >= 1);
    }
    let (host, port_opt) = match authority.split_once(':') {
        Some((h, p)) => (h, Some(p)),
        None => (authority, None),
    };
    if host != "127.0.0.1" && host != "localhost" {
        return false;
    }
    match port_opt {
        None => true,
        Some(p) => p.parse::<u16>().ok().is_some_and(|port| port >= 1),
    }
}

pub fn validate_release_base_url(
    raw: &str,
    allow_insecure_http: bool,
) -> Result<(String, bool), String> {
    let trimmed = raw.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return Err("Release base URL is empty".to_string());
    }
    if trimmed.starts_with('-')
        || trimmed.contains('?')
        || trimmed.contains('#')
        || trimmed
            .bytes()
            .any(|b| b.is_ascii_whitespace() || b.is_ascii_control())
    {
        return Err(format!("Invalid release base URL '{trimmed}'"));
    }
    if let Some(rest) = trimmed.strip_prefix("https://") {
        let authority = rest.split('/').next().unwrap_or("");
        if authority.is_empty()
            || authority.contains('@')
            || authority.contains('?')
            || authority.contains('#')
        {
            return Err(format!("Invalid HTTPS release base URL '{trimmed}'"));
        }
        return Ok((trimmed.to_string(), false));
    }
    if let Some(rest) = trimmed.strip_prefix("http://") {
        if !allow_insecure_http {
            return Err(format!(
                "Insecure HTTP release base URL '{trimmed}' rejected: HTTPS is required \
                 (set {ALLOW_INSECURE_HTTP_ENV}=1 only for local loopback tests)"
            ));
        }
        let authority = rest.split('/').next().unwrap_or("");
        if !is_valid_loopback_authority(authority) {
            return Err(format!(
                "Insecure HTTP release base URL '{trimmed}' is only permitted for loopback hosts \
                 (127.0.0.1, [::1], localhost)"
            ));
        }
        return Ok((trimmed.to_string(), true));
    }
    Err(format!(
        "Unsupported release base URL '{trimmed}': only https:// URLs are allowed"
    ))
}

fn decode_hex_32(hex: &str) -> Result<[u8; 32], String> {
    if hex.len() != 64 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("Invalid 64-character hex Ed25519 public key".to_string());
    }
    let mut out = [0u8; 32];
    for (idx, chunk) in hex.as_bytes().as_chunks::<2>().0.iter().enumerate() {
        let s = std::str::from_utf8(chunk).map_err(|_| "Invalid hex encoding".to_string())?;
        out[idx] = u8::from_str_radix(s, 16).map_err(|_| "Invalid hex byte".to_string())?;
    }
    Ok(out)
}

pub fn parse_ed25519_public_key(raw: &str) -> Result<VerifyingKey, String> {
    let body: String = raw
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with("-----"))
        .collect();
    if body.is_empty() {
        return Err("Ed25519 release signing public key is empty".to_string());
    }
    let raw_key: [u8; 32] = if body.len() == 64 && body.bytes().all(|b| b.is_ascii_hexdigit()) {
        decode_hex_32(&body)?
    } else {
        let decoded = base64::engine::general_purpose::STANDARD
            .decode(body.as_bytes())
            .map_err(|e| format!("Invalid base64 Ed25519 public key: {e}"))?;
        if decoded.len() == 44 {
            if decoded[..12] != ED25519_SPKI_PREFIX {
                return Err("Invalid Ed25519 SubjectPublicKeyInfo header".to_string());
            }
            let mut key = [0u8; 32];
            key.copy_from_slice(&decoded[12..44]);
            key
        } else if decoded.len() == 32 {
            let mut key = [0u8; 32];
            key.copy_from_slice(&decoded);
            key
        } else {
            return Err(format!(
                "Unexpected Ed25519 public key length: {} bytes (expected 32 raw or 44 SPKI)",
                decoded.len()
            ));
        }
    };
    VerifyingKey::from_bytes(&raw_key)
        .map_err(|e| format!("Invalid Ed25519 release signing public key: {e}"))
}

fn resolve_release_verifying_key(
    is_custom_loopback_http: bool,
    test_pubkey_override: Option<&str>,
) -> Result<VerifyingKey, String> {
    if let Some(override_key) = test_pubkey_override
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if !is_custom_loopback_http {
            return Err(format!(
                "{TEST_SIGNING_PUBKEY_ENV} is only permitted with a loopback HTTP \
                 AGENTSTERM_RELEASE_BASE_URL and {ALLOW_INSECURE_HTTP_ENV}=1"
            ));
        }
        return parse_ed25519_public_key(override_key);
    }
    parse_ed25519_public_key(RELEASE_SIGNING_PUBKEY_PEM)
}

pub fn verify_sha256_signature(
    sha256_bytes: &[u8],
    sig_raw: &str,
    verifying_key: &VerifyingKey,
) -> Result<(), String> {
    let compact: String = sig_raw
        .chars()
        .filter(|c| !c.is_ascii_whitespace())
        .collect();
    if compact.is_empty() {
        return Err("Release signature file is empty".to_string());
    }
    let decoded = base64::engine::general_purpose::STANDARD
        .decode(compact.as_bytes())
        .map_err(|e| format!("Invalid base64 release signature: {e}"))?;
    let sig_bytes: [u8; 64] = decoded.try_into().map_err(|v: Vec<u8>| {
        format!(
            "Invalid Ed25519 signature length: {} bytes (expected 64)",
            v.len()
        )
    })?;
    let signature = Signature::from_bytes(&sig_bytes);
    let mut payload =
        Vec::with_capacity(RELEASE_SIGNATURE_DOMAIN_PREFIX.len() + sha256_bytes.len());
    payload.extend_from_slice(RELEASE_SIGNATURE_DOMAIN_PREFIX);
    payload.extend_from_slice(sha256_bytes);
    verifying_key
        .verify_strict(&payload, &signature)
        .map_err(|_| "Release checksum Ed25519 signature verification failed".to_string())
}

pub fn compute_file_sha256(path: &Path) -> Result<String, String> {
    let mut file =
        File::open(path).map_err(|e| format!("Failed to open {}: {e}", path.display()))?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file
            .read(&mut buf)
            .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let digest = hasher.finalize();
    Ok(digest.iter().map(|b| format!("{b:02x}")).collect())
}

pub fn release_asset_name() -> Result<&'static str, String> {
    if env::consts::OS != "linux" {
        return Err(format!(
            "Unsupported OS for daemon self-update: {}",
            env::consts::OS
        ));
    }
    match env::consts::ARCH {
        "x86_64" => Ok("agentsterm-daemon-linux-x86_64"),
        "aarch64" => Ok("agentsterm-daemon-linux-aarch64"),
        other => Err(format!(
            "Unsupported architecture for daemon self-update: {other}"
        )),
    }
}

pub fn resolve_release_urls(version: &str) -> Result<ReleaseUrls, String> {
    let validated = validate_version_tag(version)?;
    let asset = release_asset_name()?;
    let env_override = env::var("AGENTSTERM_RELEASE_BASE_URL")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let allow_insecure_http = env_is_one(ALLOW_INSECURE_HTTP_ENV);
    resolve_release_urls_with_base(
        &validated,
        asset,
        env_override.as_deref(),
        allow_insecure_http,
    )
}

fn resolve_release_urls_with_base(
    validated_version: &str,
    asset: &'static str,
    env_base_override: Option<&str>,
    allow_insecure_http: bool,
) -> Result<ReleaseUrls, String> {
    let (base, is_custom_loopback_http) =
        match env_base_override.map(str::trim).filter(|s| !s.is_empty()) {
            Some(custom) => validate_release_base_url(custom, allow_insecure_http)?,
            None if validated_version == "latest" => (
                format!("{DEFAULT_GITHUB_RELEASES_BASE}/latest/download"),
                false,
            ),
            None => (
                format!("{DEFAULT_GITHUB_RELEASES_BASE}/download/{validated_version}"),
                false,
            ),
        };
    let bin_url = format!("{base}/{asset}");
    let sha_url = format!("{bin_url}.sha256");
    let sig_url = format!("{sha_url}.sig");
    Ok(ReleaseUrls {
        asset,
        bin_url,
        sha_url,
        sig_url,
        is_custom_loopback_http,
    })
}

pub fn is_self_update_supported() -> bool {
    !env_is_one("AGENTSTERM_DISABLE_SELF_UPDATE")
}

pub fn current_running_hash() -> String {
    daemon_commit()
}

fn info_matches_hash(info: &Value, target_hash: &str) -> bool {
    let commit = info.get("commit").and_then(Value::as_str).unwrap_or("");
    if !commit.is_empty() {
        return commit.eq_ignore_ascii_case(target_hash);
    }
    let build_hash = info.get("buildHash").and_then(Value::as_str).unwrap_or("");
    !build_hash.is_empty() && build_hash.eq_ignore_ascii_case(target_hash)
}

fn is_executable_file(path: &Path) -> bool {
    fs::metadata(path)
        .map(|m| m.is_file() && (m.permissions().mode() & 0o111 != 0))
        .unwrap_or(false)
}

fn read_prev_meta() -> Option<PrevMeta> {
    let raw = fs::read_to_string(update_prev_meta_path()).ok()?;
    serde_json::from_str::<PrevMeta>(&raw).ok()
}

fn read_pending_update() -> Option<PendingUpdate> {
    let raw = fs::read_to_string(update_pending_path()).ok()?;
    serde_json::from_str::<PendingUpdate>(&raw).ok()
}

fn write_pending_update(pending: &PendingUpdate) -> Result<(), String> {
    ensure_config_dir().map_err(|e| format!("Failed to create config dir: {e}"))?;
    let content = format!(
        "{}\n",
        serde_json::to_string_pretty(pending).unwrap_or_default()
    );
    write_atomic_file(&update_pending_path(), content.as_bytes(), 0o600)
        .map_err(|e| format!("Failed to write update-pending.json: {e}"))
}

fn clear_pending_update() {
    let _ = fs::remove_file(update_pending_path());
}

fn read_last_error() -> Option<String> {
    let raw = fs::read_to_string(update_last_error_path()).ok()?;
    let parsed = serde_json::from_str::<LastUpdateError>(&raw).ok()?;
    let trimmed = parsed.error.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_string())
    }
}

fn record_last_error(message: &str, target_hash: Option<&str>) {
    let _ = ensure_config_dir();
    let payload = LastUpdateError {
        error: message.to_string(),
        target_hash: target_hash.map(str::to_string),
        recorded_at: now_ms(),
    };
    let serialized = format!(
        "{}\n",
        serde_json::to_string_pretty(&payload).unwrap_or_default()
    );
    let _ = write_atomic_file(&update_last_error_path(), serialized.as_bytes(), 0o600);
}

fn clear_last_error() {
    let _ = fs::remove_file(update_last_error_path());
}

fn rollback_status_snapshot() -> (bool, Option<String>) {
    let prev = prev_daemon_path();
    if !is_executable_file(&prev) {
        return (false, None);
    }
    let running = current_running_hash();
    // Prefer the embedded build hash marker from `.prev` itself as ground truth so a crash
    // between copying `.prev` and rewriting `update-prev.json` never reports a stale hash.
    if let Ok(actual_hash) = extract_embedded_build_hash(&prev) {
        if actual_hash.eq_ignore_ascii_case(&running) {
            return (false, None);
        }
        return (true, Some(actual_hash));
    }
    match read_prev_meta() {
        Some(meta) => {
            if meta.build_hash.eq_ignore_ascii_case(&running) {
                (false, None)
            } else {
                (true, Some(meta.build_hash))
            }
        }
        None => (true, None),
    }
}

pub fn self_update_info() -> DaemonSelfUpdateInfo {
    let (rollback_available, previous_build_hash) = rollback_status_snapshot();
    DaemonSelfUpdateInfo {
        supported: is_self_update_supported(),
        rollback_available,
        previous_build_hash,
        last_error: read_last_error(),
    }
}

fn download_to_file(url: &str, dest: &Path) -> Result<(), String> {
    let (tool, ok, stderr) = if cmd_exists("curl") {
        let allowed_protos = if url.starts_with("https://") {
            "=https"
        } else {
            "=http,https"
        };
        let mut cmd = Command::new("curl");
        cmd.args([
            "-fsSL",
            "--proto",
            allowed_protos,
            "--proto-redir",
            allowed_protos,
            "--retry",
            "3",
            "--connect-timeout",
            "15",
            "--max-time",
            &DOWNLOAD_MAX_TIMEOUT.as_secs().to_string(),
            "-o",
        ])
        .arg(dest)
        .arg("--")
        .arg(url);
        let (ok, _stdout, stderr) = run_command_with_timeout(
            cmd,
            DOWNLOAD_MAX_TIMEOUT + Duration::from_secs(5),
            "downloading release with curl",
        )?;
        ("curl", ok, stderr)
    } else if cmd_exists("wget") {
        // BusyBox/Alpine compatible flags only (no GNU-only flags).
        // `-T` caps socket connect/read stalls; the parent wall-clock timeout caps slow transfers.
        let mut cmd = Command::new("wget");
        cmd.args(["-q", "-T", WGET_IO_TIMEOUT_SECS, "-O"])
            .arg(dest)
            .arg("--")
            .arg(url);
        let (ok, _stdout, stderr) =
            run_command_with_timeout(cmd, DOWNLOAD_MAX_TIMEOUT, "downloading release with wget")?;
        ("wget", ok, stderr)
    } else {
        return Err("Neither curl nor wget is available on PATH".to_string());
    };

    if !ok {
        let detail = stderr.trim();
        let detail = if detail.is_empty() {
            "non-zero exit status".to_string()
        } else {
            detail.to_string()
        };
        return Err(format!("{tool} failed to download {url}: {detail}"));
    }
    Ok(())
}

fn read_bounded_string(stream: impl Read, max_bytes: u64) -> String {
    let mut buf = Vec::new();
    let _ = stream.take(max_bytes).read_to_end(&mut buf);
    String::from_utf8_lossy(&buf).to_string()
}

fn spawn_retry_etxtbsy(cmd: &mut Command) -> std::io::Result<std::process::Child> {
    for attempt in 0..5 {
        match cmd.spawn() {
            Ok(child) => return Ok(child),
            Err(e) if e.raw_os_error() == Some(libc::ETXTBSY) && attempt < 4 => {
                thread::sleep(Duration::from_millis(20 * (attempt as u64 + 1)));
            }
            Err(e) => return Err(e),
        }
    }
    cmd.spawn()
}

fn run_command_with_timeout(
    mut cmd: Command,
    timeout: Duration,
    action: &str,
) -> Result<(bool, String, String), String> {
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    // Isolate the child in its own process group so timeout cleanup kills any grandchildren
    // that inherited stdout/stderr pipes.
    unsafe {
        cmd.pre_exec(|| {
            if libc::setsid() == -1 {
                return Err(std::io::Error::last_os_error());
            }
            Ok(())
        });
    }
    let mut child =
        spawn_retry_etxtbsy(&mut cmd).map_err(|e| format!("Failed to spawn command: {e}"))?;
    let stdout_reader = child
        .stdout
        .take()
        .map(|out| thread::spawn(move || read_bounded_string(out, COMMAND_CAPTURE_MAX_BYTES)));
    let stderr_reader = child
        .stderr
        .take()
        .map(|err| thread::spawn(move || read_bounded_string(err, COMMAND_CAPTURE_MAX_BYTES)));
    let deadline = Instant::now() + timeout;
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let stdout = stdout_reader
                    .and_then(|h| h.join().ok())
                    .unwrap_or_default();
                let stderr = stderr_reader
                    .and_then(|h| h.join().ok())
                    .unwrap_or_default();
                return Ok((status.success(), stdout, stderr));
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    crate::shell::signal_process_group(child.id(), libc::SIGKILL);
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(format!(
                        "Timed out after {}s while {action}",
                        timeout.as_secs()
                    ));
                }
                thread::sleep(Duration::from_millis(25));
            }
            Err(e) => {
                crate::shell::signal_process_group(child.id(), libc::SIGKILL);
                let _ = child.kill();
                let _ = child.wait();
                return Err(format!("Failed while {action}: {e}"));
            }
        }
    }
}

fn query_binary_hash(path: &Path) -> Result<String, String> {
    let mut cmd = Command::new(path);
    cmd.args(["version", "--hash-only"])
        .env_remove("AGENTSTERM_DAEMON_COMMIT");
    let (ok, stdout, stderr) =
        run_command_with_timeout(cmd, VERIFY_BINARY_TIMEOUT, "verifying binary")?;
    if !ok {
        let err_detail = stderr.trim();
        return Err(format!(
            "Binary verification failed ({} version --hash-only){}",
            path.display(),
            if err_detail.is_empty() {
                String::new()
            } else {
                format!(": {err_detail}")
            }
        ));
    }
    validate_build_hash(stdout.trim())
}

fn query_binary_version(path: &Path) -> String {
    let mut cmd = Command::new(path);
    cmd.arg("version").env_remove("AGENTSTERM_DAEMON_COMMIT");
    if let Ok((true, stdout, _)) =
        run_command_with_timeout(cmd, VERIFY_BINARY_TIMEOUT, "querying binary version")
    {
        if let Some(first) = stdout.split_whitespace().next() {
            if !first.is_empty() {
                return first.to_string();
            }
        }
    }
    SERVER_VERSION.to_string()
}

/// Extracts the static `AGENTSTERM_BUILD_HASH_V1:<40-hex>:END` marker directly from raw binary
/// bytes without marking the file executable or running it.
pub fn extract_embedded_build_hash_from_bytes(bytes: &[u8]) -> Result<String, String> {
    // Build prefix dynamically so this parser does not emit the contiguous marker prefix into .rodata.
    let prefix = ["AGENTSTERM_BUILD_", "HASH_V1:"].concat();
    let prefix_bytes = prefix.as_bytes();
    let suffix_bytes = b":END";
    let total_len = prefix_bytes.len() + 40 + suffix_bytes.len();
    if bytes.len() < total_len {
        return Err("Binary does not contain an embedded build hash marker".to_string());
    }

    let mut found = HashSet::new();
    let mut offset = 0usize;
    while offset + total_len <= bytes.len() {
        let Some(rel) = bytes[offset..]
            .windows(prefix_bytes.len())
            .position(|w| w == prefix_bytes)
        else {
            break;
        };
        let start = offset + rel;
        let hash_start = start + prefix_bytes.len();
        let hash_end = hash_start + 40;
        let suffix_end = hash_end + suffix_bytes.len();
        if suffix_end <= bytes.len() && &bytes[hash_end..suffix_end] == suffix_bytes {
            let candidate = &bytes[hash_start..hash_end];
            if candidate.iter().all(u8::is_ascii_hexdigit) {
                if let Ok(s) = std::str::from_utf8(candidate) {
                    found.insert(s.to_ascii_lowercase());
                }
            }
        }
        offset = start + 1;
    }

    match found.len() {
        0 => Err("Binary does not contain an embedded build hash marker".to_string()),
        1 => Ok(found.into_iter().next().unwrap()),
        _ => Err("Binary contains conflicting embedded build hash markers".to_string()),
    }
}

pub fn extract_embedded_build_hash(path: &Path) -> Result<String, String> {
    let bytes = fs::read(path)
        .map_err(|e| format!("Failed to read {} for verification: {e}", path.display()))?;
    extract_embedded_build_hash_from_bytes(&bytes)
}

fn read_installed_binary_hash(path: &Path) -> Result<String, String> {
    if let Ok(hash) = extract_embedded_build_hash(path) {
        return Ok(hash);
    }
    query_binary_hash(path)
}

fn verify_staged_binary(path: &Path, expected_hash: Option<&str>) -> Result<String, String> {
    let actual_hash = extract_embedded_build_hash(path)?;
    if let Some(expected) = expected_hash.map(str::trim).filter(|s| !s.is_empty()) {
        let expected_norm = validate_build_hash(expected)?;
        if actual_hash != expected_norm {
            return Err(format!(
                "Downloaded daemon build hash {actual_hash} does not match expected hash {expected_norm}"
            ));
        }
    }
    Ok(actual_hash)
}

fn sync_file_data(path: &Path) -> std::io::Result<()> {
    let f = File::open(path)?;
    f.sync_all()
}

fn atomic_copy_or_link(src: &Path, dest: &Path, mode: u32) -> Result<(), String> {
    if let (Ok(src_meta), Ok(dest_meta)) = (fs::metadata(src), fs::metadata(dest)) {
        if src_meta.dev() == dest_meta.dev() && src_meta.ino() == dest_meta.ino() {
            return Ok(());
        }
    }
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
    }
    let tmp_name = format!(
        ".{}.tmp.{}.{}",
        dest.file_name().and_then(|n| n.to_str()).unwrap_or("bin"),
        std::process::id(),
        next_atomic_seq()
    );
    let tmp_path = dest.with_file_name(tmp_name);
    let _ = fs::remove_file(&tmp_path);

    let linked = failpoint::check_io("update.copy_or_link_force_copy", dest).is_ok()
        && fs::hard_link(src, &tmp_path).is_ok();
    if !linked {
        if let Err(err) = failpoint::check_io("update.copy_or_link_before_copy", dest)
            .and_then(|()| fs::copy(src, &tmp_path).map(|_| ()))
        {
            let _ = fs::remove_file(&tmp_path);
            return Err(format!(
                "Failed to copy {} to {}: {err}",
                src.display(),
                tmp_path.display()
            ));
        }
        if let Err(err) = fs::set_permissions(&tmp_path, fs::Permissions::from_mode(mode)) {
            let _ = fs::remove_file(&tmp_path);
            return Err(format!("Failed to chmod {}: {err}", tmp_path.display()));
        }
        if let Err((no_cleanup, err)) =
            failpoint::check_crash("update.copy_or_link_before_sync", dest)
        {
            if !no_cleanup {
                let _ = fs::remove_file(&tmp_path);
            }
            return Err(format!(
                "Failed before syncing {}: {err}",
                tmp_path.display()
            ));
        }
        if let Err(err) = sync_file_data(&tmp_path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(format!("Failed to sync {}: {err}", tmp_path.display()));
        }
    }

    if let Err((no_cleanup, err)) =
        failpoint::check_crash("update.copy_or_link_before_rename", dest)
    {
        if !no_cleanup {
            let _ = fs::remove_file(&tmp_path);
        }
        return Err(format!(
            "Failed to atomically replace {}: {err}",
            dest.display()
        ));
    }

    if let Err(err) = fs::rename(&tmp_path, dest) {
        let _ = fs::remove_file(&tmp_path);
        return Err(format!(
            "Failed to atomically replace {}: {err}",
            dest.display()
        ));
    }
    // POSIX rename() is a no-op if tmp_path and dest refer to the same hardlinked inode.
    let _ = fs::remove_file(&tmp_path);
    if let Some(parent) = dest.parent() {
        sync_dir(parent).map_err(|e| format!("Failed to sync {}: {e}", parent.display()))?;
    }
    Ok(())
}

fn atomic_move_file(src: &Path, dest: &Path, mode: u32) -> Result<(), String> {
    fs::set_permissions(src, fs::Permissions::from_mode(mode))
        .map_err(|e| format!("Failed to chmod {}: {e}", src.display()))?;
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
    }
    failpoint::check_str("update.move_before_sync", dest)?;
    sync_file_data(src).map_err(|e| format!("Failed to sync {}: {e}", src.display()))?;
    failpoint::check_str("update.move_before_rename", dest)?;
    if fs::rename(src, dest).is_ok() {
        if let Some(parent) = dest.parent() {
            sync_dir(parent).map_err(|e| format!("Failed to sync {}: {e}", parent.display()))?;
        }
        return Ok(());
    }
    atomic_copy_or_link(src, dest, mode)?;
    let _ = fs::remove_file(src);
    Ok(())
}

pub fn download_and_stage<F>(
    version: &str,
    expected_hash: Option<&str>,
    on_phase: F,
) -> Result<StagedBinary, String>
where
    F: Fn(&str),
{
    let validated_version = validate_version_tag(version)?;
    let normalized_expected = match expected_hash.map(str::trim).filter(|s| !s.is_empty()) {
        Some(h) => Some(validate_build_hash(h)?),
        None => None,
    };

    on_phase("checking");
    let urls = resolve_release_urls(&validated_version)?;
    let test_pubkey_override = env::var(TEST_SIGNING_PUBKEY_ENV)
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let verifying_key = resolve_release_verifying_key(
        urls.is_custom_loopback_http,
        test_pubkey_override.as_deref(),
    )?;

    ensure_config_dir().map_err(|e| format!("Failed to create config dir: {e}"))?;
    let tmp_root = tmp_dir();
    fs::create_dir_all(&tmp_root)
        .map_err(|e| format!("Failed to create {}: {e}", tmp_root.display()))?;
    let _ = fs::set_permissions(&tmp_root, fs::Permissions::from_mode(0o700));
    fs::create_dir_all(bin_dir())
        .map_err(|e| format!("Failed to create {}: {e}", bin_dir().display()))?;

    let work_dir = tmp_root.join(format!(
        "self-update-{}-{}",
        std::process::id(),
        next_atomic_seq()
    ));
    fs::create_dir_all(&work_dir)
        .map_err(|e| format!("Failed to create {}: {e}", work_dir.display()))?;
    let _ = fs::set_permissions(&work_dir, fs::Permissions::from_mode(0o700));
    let _guard = TempDirGuard(work_dir.clone());

    let sha_file = work_dir.join("checksum.sha256");
    download_to_file(&urls.sha_url, &sha_file)?;
    let sig_file = work_dir.join("checksum.sha256.sig");
    download_to_file(&urls.sig_url, &sig_file)?;

    let sha_bytes =
        fs::read(&sha_file).map_err(|e| format!("Failed to read downloaded checksum: {e}"))?;
    let sig_raw = fs::read_to_string(&sig_file)
        .map_err(|e| format!("Failed to read downloaded signature: {e}"))?;
    verify_sha256_signature(&sha_bytes, &sig_raw, &verifying_key)?;

    let sha_raw = String::from_utf8(sha_bytes)
        .map_err(|e| format!("Downloaded checksum file is not valid UTF-8: {e}"))?;
    let expected_sha = parse_sha256_file_for_asset(&sha_raw, Some(urls.asset))?;

    on_phase("downloading");
    let bin_file = work_dir.join("agentsterm-daemon");
    download_to_file(&urls.bin_url, &bin_file)?;
    let _ = fs::set_permissions(&bin_file, fs::Permissions::from_mode(0o600));

    on_phase("verifying");
    let actual_sha = compute_file_sha256(&bin_file)?;
    if actual_sha != expected_sha {
        return Err(format!(
            "SHA-256 mismatch for {}: expected {expected_sha}, got {actual_sha}",
            urls.bin_url
        ));
    }

    let build_hash = verify_staged_binary(&bin_file, normalized_expected.as_deref())?;

    let staged_path = staged_daemon_path();
    atomic_move_file(&bin_file, &staged_path, 0o755)?;
    Ok(StagedBinary {
        staged_path,
        build_hash,
        sha256: expected_sha,
    })
}

/// Anti-clobber backup: only overwrites `agentsterm-daemon.prev` when replacing a confirmed-healthy
/// binary (no `update-pending.json`) whose build hash differs from `new_build_hash`.
pub fn backup_current_binary_if_healthy(new_build_hash: &str) -> Result<Option<String>, String> {
    if update_pending_path().exists() {
        log_warn("Skipping .prev backup because an unconfirmed update is still pending");
        return Ok(read_prev_meta().map(|m| m.build_hash));
    }

    let installed = installed_daemon_path();
    let src = if installed.is_file() {
        installed
    } else if let Ok(exe) = env::current_exe() {
        if exe.is_file() {
            exe
        } else {
            return Ok(read_prev_meta().map(|m| m.build_hash));
        }
    } else {
        return Ok(read_prev_meta().map(|m| m.build_hash));
    };

    let current_hash = match read_installed_binary_hash(&src) {
        Ok(h) => h,
        Err(err) => {
            log_warn(&format!(
                "Skipping .prev backup because current binary {} could not be verified: {err}",
                src.display()
            ));
            return Ok(read_prev_meta().map(|m| m.build_hash));
        }
    };

    if current_hash.eq_ignore_ascii_case(new_build_hash) {
        return Ok(read_prev_meta().map(|m| m.build_hash));
    }

    let current_version = query_binary_version(&src);
    let prev_path = prev_daemon_path();
    atomic_copy_or_link(&src, &prev_path, 0o755)?;
    failpoint::check_str("update.backup_after_prev_copy", &prev_path)?;
    let meta = PrevMeta {
        build_hash: current_hash.clone(),
        version: current_version,
        saved_at: now_ms(),
    };
    let serialized = format!(
        "{}\n",
        serde_json::to_string_pretty(&meta).unwrap_or_default()
    );
    if let Err(e) = write_atomic_file(&update_prev_meta_path(), serialized.as_bytes(), 0o600) {
        // Remove any older `update-prev.json` so rollback status never reports a stale hash
        // that disagrees with the newly copied `.prev` binary.
        let _ = fs::remove_file(update_prev_meta_path());
        return Err(format!("Failed to write update-prev.json: {e}"));
    }
    Ok(Some(current_hash))
}

fn swap_staged_into_installed(staged_path: &Path) -> Result<PathBuf, String> {
    let dest = installed_daemon_path();
    atomic_move_file(staged_path, &dest, 0o755)?;
    ensure_app_cli_symlinks(&dest);
    Ok(dest)
}

pub fn restore_prev_into_installed() -> Result<PathBuf, String> {
    let prev = prev_daemon_path();
    if !prev.is_file() {
        return Err(format!(
            "No previous daemon backup found at {}",
            prev.display()
        ));
    }
    let dest = installed_daemon_path();
    atomic_copy_or_link(&prev, &dest, 0o755)?;
    ensure_app_cli_symlinks(&dest);
    Ok(dest)
}

fn is_running_under_systemd() -> bool {
    if env_is_one("AGENTSTERM_NO_SYSTEMD") {
        return false;
    }
    env::var("INVOCATION_ID")
        .map(|v| !v.trim().is_empty())
        .unwrap_or(false)
}

fn rollback_watch_timeout_secs() -> u64 {
    env::var("AGENTSTERM_ROLLBACK_WATCH_TIMEOUT_SECS")
        .ok()
        .and_then(|s| s.trim().parse::<u64>().ok())
        .filter(|&s| s >= 1)
        .unwrap_or(DEFAULT_ROLLBACK_WATCH_TIMEOUT_SECS)
}

fn open_watchdog_log_stdio() -> (Stdio, Stdio) {
    let _ = ensure_config_dir();
    if let Ok(file) = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .open(daemon_log_path())
    {
        if let Ok(err_file) = file.try_clone() {
            return (Stdio::from(file), Stdio::from(err_file));
        }
    }
    (Stdio::null(), Stdio::null())
}

fn spawn_rollback_watchdog(host: &str, port: u16, target_hash: &str) {
    let prev = prev_daemon_path();
    if !is_executable_file(&prev) {
        log_warn("Cannot spawn rollback-watch: no executable agentsterm-daemon.prev backup");
        return;
    }

    let timeout = rollback_watch_timeout_secs();
    let use_systemd = is_running_under_systemd();

    let mut watch_args: Vec<String> = vec![
        "rollback-watch".to_string(),
        "--host".to_string(),
        host.to_string(),
        "--port".to_string(),
        port.to_string(),
        "--target-hash".to_string(),
        target_hash.to_string(),
        "--timeout".to_string(),
        timeout.to_string(),
    ];
    if use_systemd {
        watch_args.push("--systemd".to_string());
    }

    if use_systemd && cmd_exists("systemd-run") {
        let (out_io, err_io) = open_watchdog_log_stdio();
        let mut cmd = Command::new("systemd-run");
        cmd.args(["--user", "--scope", "--quiet", "--collect", "--"])
            .arg(&prev)
            .args(&watch_args)
            .env_remove("AGENTSTERM_DAEMON_COMMIT")
            .stdin(Stdio::null())
            .stdout(out_io)
            .stderr(err_io);
        match cmd.spawn() {
            Ok(_) => {
                log_info("Spawned rollback-watch in isolated systemd --user scope");
                return;
            }
            Err(err) => {
                log_warn(&format!(
                    "systemd-run --user --scope failed ({err}); falling back to setsid for rollback-watch"
                ));
            }
        }
    }

    let (out_io, err_io) = open_watchdog_log_stdio();
    let mut cmd = Command::new(&prev);
    cmd.args(&watch_args)
        .env_remove("AGENTSTERM_DAEMON_COMMIT")
        .stdin(Stdio::null())
        .stdout(out_io)
        .stderr(err_io);
    unsafe {
        cmd.pre_exec(|| {
            if libc::setsid() == -1 {
                return Err(std::io::Error::last_os_error());
            }
            Ok(())
        });
    }
    if let Err(err) = cmd.spawn() {
        log_warn(&format!("Failed to spawn rollback-watch watchdog: {err}"));
    } else {
        log_info("Spawned detached rollback-watch watchdog");
    }
}

fn cleanup_stale_update_artifacts() {
    sweep_stale_tmp_files(&agents_term_home(), true);
    sweep_stale_tmp_files(&bin_dir(), true);
    let Ok(entries) = fs::read_dir(tmp_dir()) else {
        return;
    };
    let my_pid = std::process::id() as i32;
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        let Some(rest) = name.strip_prefix("self-update-") else {
            continue;
        };
        let Some(pid) = rest
            .split('-')
            .next()
            .and_then(|s| s.parse::<i32>().ok())
            .filter(|&p| p > 0)
        else {
            continue;
        };
        let stale = if pid == my_pid {
            true
        } else {
            unsafe { libc::kill(pid, 0) != 0 }
        };
        if stale {
            let _ = fs::remove_dir_all(entry.path());
        }
    }
}

/// Startup crash-loop guard called in `serve` right after acquiring `DaemonLock`.
/// If `update-pending.json` shows `attempts >= 2`, restores `.prev` and returns a `RestartPlan`
/// to `execv()` `.prev`; otherwise increments `attempts`.
pub fn check_startup_crash_loop_guard(
    serve_args: &[String],
) -> Result<Option<RestartPlan>, String> {
    cleanup_stale_update_artifacts();

    let pending_path = update_pending_path();
    if !pending_path.exists() {
        return Ok(None);
    }
    let Some(mut pending) = read_pending_update() else {
        clear_pending_update();
        return Ok(None);
    };

    let running = current_running_hash();
    // If we crashed after writing `update-pending.json` before the binary swap, or crashed
    // after restoring `.prev` before clearing `update-pending.json`, the running and installed
    // binary already match `previous_hash` (not `target_hash`). Clear the stale pending marker
    // cleanly without triggering a bogus crash-loop rollback.
    if !pending.target_hash.eq_ignore_ascii_case(&running)
        && pending
            .previous_hash
            .as_deref()
            .is_some_and(|prev| prev.eq_ignore_ascii_case(&running))
    {
        let installed = installed_daemon_path();
        let installed_is_prev = !installed.is_file()
            || read_installed_binary_hash(&installed)
                .map(|h| h.eq_ignore_ascii_case(&running))
                .unwrap_or(false);
        if installed_is_prev {
            clear_pending_update();
            log_info(&format!(
                "Cleared stale update-pending.json (daemon already running previous build {})",
                &running[..running.len().min(12)]
            ));
            return Ok(None);
        }
    }

    if pending.attempts >= 2 {
        log_error(&format!(
            "Update crash-loop detected for target build {} after {} failed attempts; restoring previous daemon",
            &pending.target_hash[..pending.target_hash.len().min(12)],
            pending.attempts
        ));
        if is_executable_file(&prev_daemon_path()) {
            record_last_error(
                &format!(
                    "Updated daemon ({}) crash-looped on startup; automatically rolled back to previous build.",
                    &pending.target_hash[..pending.target_hash.len().min(12)]
                ),
                Some(&pending.target_hash),
            );
            let restored = restore_prev_into_installed()?;
            failpoint::check_str("update.rollback_after_restore", &restored)?;
            clear_pending_update();
            return Ok(Some(RestartPlan {
                binary_path: restored,
                serve_args: serve_args.to_vec(),
            }));
        }
        clear_pending_update();
        return Ok(None);
    }

    pending.attempts += 1;
    write_pending_update(&pending)?;
    Ok(None)
}

/// Health confirmation called once `StateStore::new()` and `TcpListener::bind()` succeed in `run_daemon`.
pub fn confirm_daemon_healthy() {
    let Some(pending) = read_pending_update() else {
        return;
    };
    let running = current_running_hash();
    if pending.target_hash.eq_ignore_ascii_case(&running)
        || pending.target_hash.eq_ignore_ascii_case(BUILD_HASH)
    {
        clear_pending_update();
        clear_last_error();
        log_info(&format!(
            "Confirmed healthy daemon update ({}); cleared update-pending.json",
            &pending.target_hash[..pending.target_hash.len().min(12)]
        ));
    } else if pending
        .previous_hash
        .as_deref()
        .is_some_and(|prev| prev.eq_ignore_ascii_case(&running))
    {
        clear_pending_update();
        log_info(&format!(
            "Confirmed daemon healthy on previous build ({}); cleared stale update-pending.json",
            &running[..running.len().min(12)]
        ));
    }
}

fn read_pid_file(path: &Path) -> Option<i32> {
    fs::read_to_string(path)
        .ok()?
        .lines()
        .next()?
        .trim()
        .parse::<i32>()
        .ok()
        .filter(|&p| p > 1)
}

fn stop_stuck_daemon_for_this_home() {
    let my_pid = std::process::id() as i32;
    let mut pids = HashSet::new();
    if let Some(p) = read_pid_file(&daemon_lock_path()) {
        pids.insert(p);
    }
    if let Some(p) = read_pid_file(&daemon_pid_path()) {
        pids.insert(p);
    }
    for pid in pids {
        if pid != my_pid {
            log_warn(&format!(
                "rollback-watch stopping stuck daemon pid {pid} for this AGENTSTERM_HOME"
            ));
            kill_pid_gracefully(pid);
        }
    }
}

fn rollback_watch_restore_and_clear(reason: &str, target_hash: &str) -> Result<PathBuf, String> {
    log_error(&format!("rollback-watch: {reason}"));
    record_last_error(reason, Some(target_hash));

    let restored = restore_prev_into_installed()
        .map_err(|err| format!("rollback-watch failed to restore .prev: {err}"))?;
    // Clear `update-pending.json` only AFTER `.prev` is atomically restored into the installed path,
    // so a failed restore never disables the startup crash-loop guard.
    failpoint::check_str("update.rollback_after_restore", &restored)
        .map_err(|err| format!("rollback-watch interrupted after restore: {err}"))?;
    clear_pending_update();
    Ok(restored)
}

fn run_rollback_watch(
    host: String,
    port: u16,
    target_hash: String,
    timeout_secs: u64,
    use_systemd: bool,
) -> i32 {
    env::remove_var("AGENTSTERM_DAEMON_COMMIT");
    let cfg = load_or_create_config();
    let probe_host = if host == "0.0.0.0" {
        "127.0.0.1"
    } else {
        host.as_str()
    };

    // Give the parent daemon a brief window to finish graceful shutdown and execv().
    thread::sleep(Duration::from_millis(250));

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(1));
    let mut last_err = "no response yet".to_string();

    while Instant::now() < deadline {
        match probe_info(probe_host, port, &cfg.token) {
            Ok(info) => {
                if info_matches_hash(&info, &target_hash) {
                    clear_pending_update();
                    log_info(&format!(
                        "rollback-watch confirmed target build {} is healthy on {probe_host}:{port}",
                        &target_hash[..target_hash.len().min(12)]
                    ));
                    return 0;
                }
                let got = info
                    .get("commit")
                    .or_else(|| info.get("buildHash"))
                    .and_then(Value::as_str)
                    .unwrap_or("unknown");
                if !update_pending_path().exists() {
                    // Already rolled back (e.g., by crash-loop guard or manual rollback) and healthy.
                    log_info(&format!(
                        "rollback-watch observed update-pending.json cleared and daemon healthy on {got}; exiting"
                    ));
                    return 0;
                }
                last_err = format!(
                    "daemon reported build {}, expected {}",
                    &got[..got.len().min(12)],
                    &target_hash[..target_hash.len().min(12)]
                );
            }
            Err(err) => {
                last_err = err;
            }
        }
        thread::sleep(Duration::from_millis(300));
    }

    let short_target = &target_hash[..target_hash.len().min(12)];
    let reason = format!(
        "Updated daemon ({short_target}) failed to become healthy within {timeout_secs}s ({last_err}); automatically rolled back to previous build."
    );
    let restored = match rollback_watch_restore_and_clear(&reason, &target_hash) {
        Ok(path) => path,
        Err(err) => {
            log_error(&err);
            return 1;
        }
    };

    stop_stuck_daemon_for_this_home();

    if use_systemd && !env_is_one("AGENTSTERM_NO_SYSTEMD") && cmd_exists("systemctl") {
        let status = Command::new("systemctl")
            .args(["--user", "restart", UNIT_NAME])
            .status();
        match status {
            Ok(s) if s.success() => {
                log_info("rollback-watch restarted restored daemon via systemctl --user");
            }
            other => {
                log_warn(&format!(
                    "rollback-watch systemctl restart failed ({other:?}); falling back to detached spawn"
                ));
                if let Err(err) = spawn_detached_daemon(&restored, &host, port) {
                    log_error(&format!(
                        "rollback-watch failed to spawn restored daemon: {err}"
                    ));
                    return 1;
                }
            }
        }
    } else if let Err(err) = spawn_detached_daemon(&restored, &host, port) {
        log_error(&format!(
            "rollback-watch failed to spawn restored daemon: {err}"
        ));
        return 1;
    }

    let recovery_deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < recovery_deadline {
        if probe_info(probe_host, port, &cfg.token).is_ok() {
            log_info("rollback-watch confirmed restored previous daemon is healthy");
            return 0;
        }
        thread::sleep(Duration::from_millis(250));
    }
    log_error("rollback-watch restored previous binary but daemon did not become healthy in 10s");
    1
}

/// CLI entrypoint for `agentsterm-daemon update <version> [--expected-hash HASH] [--stage-only] [--force] [--host HOST] [--port PORT]`.
pub fn run_update_cli(args: &[String], default_port: u16) -> i32 {
    if !is_self_update_supported() {
        eprintln!("ERROR: Self-update is disabled via AGENTSTERM_DISABLE_SELF_UPDATE=1");
        return 1;
    }

    let mut version: Option<String> = None;
    let mut expected_hash: Option<String> = None;
    let mut stage_only = false;
    let mut force = false;
    let mut host: Option<String> = None;
    let mut port_override: Option<u16> = None;

    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "-h" || arg == "--help" {
            println!(
                "usage: agentsterm-daemon update [<version>] [--expected-hash HASH] [--stage-only] [--force] [--host HOST] [--port PORT]"
            );
            return 0;
        } else if arg == "--expected-hash" && i + 1 < args.len() {
            i += 1;
            expected_hash = Some(args[i].clone());
        } else if let Some(v) = arg.strip_prefix("--expected-hash=") {
            expected_hash = Some(v.to_string());
        } else if arg == "--stage-only" {
            stage_only = true;
        } else if arg == "--force" {
            force = true;
        } else if arg == "--host" && i + 1 < args.len() {
            i += 1;
            host = Some(args[i].clone());
        } else if let Some(v) = arg.strip_prefix("--host=") {
            host = Some(v.to_string());
        } else if arg == "--port" && i + 1 < args.len() {
            i += 1;
            match args[i].parse::<u16>() {
                Ok(p) if p >= 1 => port_override = Some(p),
                _ => {
                    eprintln!("ERROR: Invalid --port value '{}'", args[i]);
                    return 2;
                }
            }
        } else if let Some(v) = arg.strip_prefix("--port=") {
            match v.parse::<u16>() {
                Ok(p) if p >= 1 => port_override = Some(p),
                _ => {
                    eprintln!("ERROR: Invalid --port value '{v}'");
                    return 2;
                }
            }
        } else if !arg.starts_with('-') && version.is_none() {
            version = Some(arg.clone());
        } else {
            eprintln!("ERROR: Unknown argument for update: {arg}");
            return 2;
        }
        i += 1;
    }

    let target_version = version.unwrap_or_else(|| "latest".to_string());
    if let Err(err) = validate_version_tag(&target_version) {
        eprintln!("ERROR: {err}");
        return 2;
    }
    if let Some(ref h) = expected_hash {
        if let Err(err) = validate_build_hash(h) {
            eprintln!("ERROR: {err}");
            return 2;
        }
    }

    let staged = match download_and_stage(&target_version, expected_hash.as_deref(), |phase| {
        println!(">>> Self-update phase: {phase}");
    }) {
        Ok(s) => s,
        Err(err) => {
            eprintln!("ERROR: {err}");
            return 3;
        }
    };

    if stage_only {
        println!(
            ">>> Staged verified daemon build {} at {}",
            staged.build_hash,
            staged.staged_path.display()
        );
        return 0;
    }

    let installed = installed_daemon_path();
    if !force && installed.is_file() {
        if let Ok(installed_hash) = read_installed_binary_hash(&installed) {
            if installed_hash.eq_ignore_ascii_case(&staged.build_hash) {
                let _ = fs::remove_file(&staged.staged_path);
                println!(
                    ">>> Installed daemon already matches target build {} (use --force to reinstall)",
                    staged.build_hash
                );
                return 0;
            }
        }
    }

    let prev_hash = match backup_current_binary_if_healthy(&staged.build_hash) {
        Ok(h) => h,
        Err(err) => {
            eprintln!("ERROR: Failed to back up current daemon binary: {err}");
            let _ = fs::remove_file(&staged.staged_path);
            return 1;
        }
    };

    let prior_pending = read_pending_update();
    let pending = PendingUpdate {
        target_hash: staged.build_hash.clone(),
        previous_hash: prev_hash,
        started_at: now_ms(),
        attempts: 0,
    };
    if let Err(err) = write_pending_update(&pending) {
        eprintln!("ERROR: {err}");
        let _ = fs::remove_file(&staged.staged_path);
        return 1;
    }

    let new_bin = match swap_staged_into_installed(&staged.staged_path) {
        Ok(p) => p,
        Err(err) => {
            match prior_pending {
                Some(ref prev) => {
                    let _ = write_pending_update(prev);
                }
                None => clear_pending_update(),
            }
            eprintln!("ERROR: Failed to replace installed daemon binary: {err}");
            return 1;
        }
    };

    let cfg = load_or_create_config();
    let effective_host = host.or(cfg.host);
    let effective_port = port_override.or(cfg.port).unwrap_or(default_port);

    let install_ok = run_install_child(&new_bin, effective_host.as_deref(), effective_port, true);
    if install_ok {
        clear_pending_update();
        clear_last_error();
        return 0;
    }

    let err_msg = format!(
        "CLI update to build {} failed during install; attempting automatic rollback",
        &staged.build_hash[..staged.build_hash.len().min(12)]
    );
    eprintln!("ERROR: {err_msg}");
    record_last_error(&err_msg, Some(&staged.build_hash));

    if is_executable_file(&prev_daemon_path()) {
        match restore_prev_into_installed() {
            Ok(restored) => {
                clear_pending_update();
                let _ =
                    run_install_child(&restored, effective_host.as_deref(), effective_port, true);
            }
            Err(err) => {
                eprintln!("ERROR: Auto-rollback failed to restore previous binary: {err}");
            }
        }
    }
    4
}

/// CLI entrypoint for `agentsterm-daemon rollback [--host HOST] [--port PORT]`
/// (and `~/.agents-term/bin/agentsterm-daemon.prev rollback`).
pub fn run_rollback_cli(args: &[String], default_port: u16) -> i32 {
    let mut host: Option<String> = None;
    let mut port_override: Option<u16> = None;

    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "-h" || arg == "--help" {
            println!("usage: agentsterm-daemon rollback [--host HOST] [--port PORT]");
            return 0;
        } else if arg == "--host" && i + 1 < args.len() {
            i += 1;
            host = Some(args[i].clone());
        } else if let Some(v) = arg.strip_prefix("--host=") {
            host = Some(v.to_string());
        } else if arg == "--port" && i + 1 < args.len() {
            i += 1;
            match args[i].parse::<u16>() {
                Ok(p) if p >= 1 => port_override = Some(p),
                _ => {
                    eprintln!("ERROR: Invalid --port value '{}'", args[i]);
                    return 2;
                }
            }
        } else if let Some(v) = arg.strip_prefix("--port=") {
            match v.parse::<u16>() {
                Ok(p) if p >= 1 => port_override = Some(p),
                _ => {
                    eprintln!("ERROR: Invalid --port value '{v}'");
                    return 2;
                }
            }
        } else {
            eprintln!("ERROR: Unknown argument for rollback: {arg}");
            return 2;
        }
        i += 1;
    }

    let restored = match restore_prev_into_installed() {
        Ok(p) => p,
        Err(err) => {
            eprintln!("ERROR: {err}");
            return 1;
        }
    };
    clear_pending_update();
    clear_last_error();
    let _ = fs::remove_file(staged_daemon_path());

    let cfg = load_or_create_config();
    let effective_host = host.or(cfg.host);
    let effective_port = port_override.or(cfg.port).unwrap_or(default_port);

    if run_install_child(&restored, effective_host.as_deref(), effective_port, true) {
        0
    } else {
        4
    }
}

/// CLI entrypoint for `agentsterm-daemon rollback-watch ...`.
pub fn run_rollback_watch_cli(args: &[String], default_port: u16) -> i32 {
    let mut host: Option<String> = None;
    let mut port: u16 = default_port;
    let mut target_hash: Option<String> = None;
    let mut timeout_secs: u64 = rollback_watch_timeout_secs();
    let mut use_systemd = false;

    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "--host" {
            if i + 1 >= args.len() {
                eprintln!("ERROR: --host requires a value");
                return 2;
            }
            i += 1;
            let v = args[i].trim();
            if v.is_empty() {
                eprintln!("ERROR: --host value must not be empty");
                return 2;
            }
            host = Some(v.to_string());
        } else if let Some(v) = arg.strip_prefix("--host=") {
            let v = v.trim();
            if v.is_empty() {
                eprintln!("ERROR: --host value must not be empty");
                return 2;
            }
            host = Some(v.to_string());
        } else if arg == "--port" {
            if i + 1 >= args.len() {
                eprintln!("ERROR: --port requires a value");
                return 2;
            }
            i += 1;
            match args[i].parse::<u16>() {
                Ok(p) if p >= 1 => port = p,
                _ => {
                    eprintln!("ERROR: Invalid --port value '{}'", args[i]);
                    return 2;
                }
            }
        } else if let Some(v) = arg.strip_prefix("--port=") {
            match v.parse::<u16>() {
                Ok(p) if p >= 1 => port = p,
                _ => {
                    eprintln!("ERROR: Invalid --port value '{v}'");
                    return 2;
                }
            }
        } else if arg == "--target-hash" {
            if i + 1 >= args.len() {
                eprintln!("ERROR: --target-hash requires a value");
                return 2;
            }
            i += 1;
            let v = args[i].trim();
            if v.is_empty() {
                eprintln!("ERROR: --target-hash value must not be empty");
                return 2;
            }
            target_hash = Some(v.to_string());
        } else if let Some(v) = arg.strip_prefix("--target-hash=") {
            let v = v.trim();
            if v.is_empty() {
                eprintln!("ERROR: --target-hash value must not be empty");
                return 2;
            }
            target_hash = Some(v.to_string());
        } else if arg == "--timeout" {
            if i + 1 >= args.len() {
                eprintln!("ERROR: --timeout requires a value");
                return 2;
            }
            i += 1;
            match args[i].parse::<u64>() {
                Ok(t) if t >= 1 => timeout_secs = t,
                _ => {
                    eprintln!("ERROR: Invalid --timeout value '{}'", args[i]);
                    return 2;
                }
            }
        } else if let Some(v) = arg.strip_prefix("--timeout=") {
            match v.parse::<u64>() {
                Ok(t) if t >= 1 => timeout_secs = t,
                _ => {
                    eprintln!("ERROR: Invalid --timeout value '{v}'");
                    return 2;
                }
            }
        } else if arg == "--systemd" {
            use_systemd = true;
        } else {
            eprintln!("ERROR: Unknown argument for rollback-watch: {arg}");
            return 2;
        }
        i += 1;
    }

    let Some(target) = target_hash else {
        eprintln!("ERROR: rollback-watch requires --target-hash");
        return 2;
    };
    let Some(resolved_host) = host
        .or_else(|| load_or_create_config().host)
        .or_else(|| detect_tailscale_ip(false))
    else {
        eprintln!("ERROR: rollback-watch requires --host or an active Tailscale IPv4 address");
        return 3;
    };
    run_rollback_watch(resolved_host, port, target, timeout_secs, use_systemd)
}

fn run_install_child(bin: &Path, host: Option<&str>, port: u16, force_restart: bool) -> bool {
    let mut cmd = Command::new(bin);
    cmd.arg("install");
    if let Some(h) = host.filter(|s| !s.trim().is_empty()) {
        cmd.args(["--host", h]);
    }
    cmd.args(["--port", &port.to_string()]);
    if force_restart {
        cmd.arg("--force-restart");
    }
    cmd.env_remove("AGENTSTERM_DAEMON_COMMIT");
    match cmd.status() {
        Ok(status) => status.success(),
        Err(err) => {
            eprintln!("ERROR: Failed to execute {} install: {err}", bin.display());
            false
        }
    }
}

struct UpdateStateInner {
    generation: u64,
    phase: UpdatePhase,
    target_version: Option<String>,
    target_build_hash: Option<String>,
    when_busy: Option<WhenBusy>,
    staged_path: Option<PathBuf>,
    pending_is_rollback: bool,
    detail: Option<String>,
    error: Option<String>,
    updated_at: i64,
}

impl UpdateStateInner {
    fn new() -> Self {
        Self {
            generation: 0,
            phase: UpdatePhase::Idle,
            target_version: None,
            target_build_hash: None,
            when_busy: None,
            staged_path: None,
            pending_is_rollback: false,
            detail: None,
            error: None,
            updated_at: now_ms(),
        }
    }
}

pub struct UpdateManager {
    host: String,
    port: u16,
    /// The `serve --trace-dir` folder, passed on to the daemon this one restarts into.
    trace_dir: Option<PathBuf>,
    runner: AgentRunner,
    broadcast: Arc<dyn Fn(WsServerEvent) + Send + Sync>,
    restart_tx: Mutex<Option<tokio::sync::oneshot::Sender<RestartPlan>>>,
    inner: Mutex<UpdateStateInner>,
}

#[derive(Clone)]
struct UpdateStateSnapshot {
    phase: UpdatePhase,
    target_version: Option<String>,
    target_build_hash: Option<String>,
    when_busy: Option<WhenBusy>,
    detail: Option<String>,
    error: Option<String>,
    updated_at: i64,
}

/// Performs the backup -> write pending marker -> atomic swap sequence so `update-pending.json`
/// is always durable on disk before the installed binary changes.
fn prepare_staged_update_for_restart(
    staged_path: &Path,
    target_hash: &str,
) -> Result<PathBuf, String> {
    let prev_hash = backup_current_binary_if_healthy(target_hash)
        .map_err(|err| format!("Failed to back up current daemon binary: {err}"))?;

    let prior_pending = read_pending_update();
    let pending = PendingUpdate {
        target_hash: target_hash.to_string(),
        previous_hash: prev_hash,
        started_at: now_ms(),
        attempts: 0,
    };
    write_pending_update(&pending)?;
    failpoint::check_str("update.restart_after_pending_write", &update_pending_path())?;

    let installed = match swap_staged_into_installed(staged_path) {
        Ok(p) => p,
        Err(err) => {
            match prior_pending {
                Some(ref prev) => {
                    let _ = write_pending_update(prev);
                }
                None => clear_pending_update(),
            }
            return Err(format!("Failed to install staged daemon binary: {err}"));
        }
    };
    failpoint::check_str("update.restart_after_swap", &installed)?;
    Ok(installed)
}

/// Restores `.prev` into the installed binary path BEFORE clearing `update-pending.json` and
/// `update-last-error.json`, so a failed or interrupted restore never drops crash-loop protection.
fn prepare_rollback_for_restart() -> Result<PathBuf, String> {
    let restored = restore_prev_into_installed()
        .map_err(|err| format!("Rollback failed to restore previous binary: {err}"))?;
    failpoint::check_str("update.rollback_after_restore", &restored)?;
    clear_pending_update();
    clear_last_error();
    Ok(restored)
}

impl UpdateManager {
    pub fn new(
        host: String,
        port: u16,
        trace_dir: Option<PathBuf>,
        runner: AgentRunner,
        broadcast: Arc<dyn Fn(WsServerEvent) + Send + Sync>,
        restart_tx: tokio::sync::oneshot::Sender<RestartPlan>,
    ) -> Arc<Self> {
        Arc::new(Self {
            host,
            port,
            trace_dir,
            runner,
            broadcast,
            restart_tx: Mutex::new(Some(restart_tx)),
            inner: Mutex::new(UpdateStateInner::new()),
        })
    }

    fn serve_args(&self) -> Vec<String> {
        let mut args = vec![
            "serve".to_string(),
            "--host".to_string(),
            self.host.clone(),
            "--port".to_string(),
            self.port.to_string(),
        ];
        if let Some(dir) = &self.trace_dir {
            args.push("--trace-dir".to_string());
            args.push(dir.to_string_lossy().into_owned());
        }
        args
    }

    fn snapshot_locked(inner: &UpdateStateInner) -> UpdateStateSnapshot {
        UpdateStateSnapshot {
            phase: inner.phase,
            target_version: inner.target_version.clone(),
            target_build_hash: inner.target_build_hash.clone(),
            when_busy: inner.when_busy,
            detail: inner.detail.clone(),
            error: inner.error.clone(),
            updated_at: inner.updated_at,
        }
    }

    fn build_status_blocking(&self, snap: UpdateStateSnapshot) -> DaemonUpdateStatus {
        let active_tabs = self.runner.active_tab_ids();
        let active_turns_count = active_tabs.len();
        let (rollback_available, previous_build_hash) = rollback_status_snapshot();
        let last_error = read_last_error();
        DaemonUpdateStatus {
            state: snap.phase.as_str().to_string(),
            target_version: snap.target_version,
            target_build_hash: snap.target_build_hash,
            current_build_hash: current_running_hash(),
            active_tab_ids: active_tabs,
            active_turns_count,
            when_busy: snap.when_busy.map(|w| w.as_str().to_string()),
            detail: snap.detail,
            error: snap.error,
            rollback_available,
            previous_build_hash,
            last_error,
            updated_at: snap.updated_at,
        }
    }

    async fn build_status_async(self: &Arc<Self>, snap: UpdateStateSnapshot) -> DaemonUpdateStatus {
        let mgr = Arc::clone(self);
        let fallback_snap = snap.clone();
        tokio::task::spawn_blocking(move || mgr.build_status_blocking(snap))
            .await
            .unwrap_or_else(|_| {
                let active_tabs = self.runner.active_tab_ids();
                let active_turns_count = active_tabs.len();
                DaemonUpdateStatus {
                    state: fallback_snap.phase.as_str().to_string(),
                    target_version: fallback_snap.target_version,
                    target_build_hash: fallback_snap.target_build_hash,
                    current_build_hash: current_running_hash(),
                    active_tab_ids: active_tabs,
                    active_turns_count,
                    when_busy: fallback_snap.when_busy.map(|w| w.as_str().to_string()),
                    detail: fallback_snap.detail,
                    error: fallback_snap.error,
                    rollback_available: false,
                    previous_build_hash: None,
                    last_error: None,
                    updated_at: fallback_snap.updated_at,
                }
            })
    }

    pub async fn status_async(self: &Arc<Self>) -> DaemonUpdateStatus {
        let snap = {
            let inner = lock_or_recover(&self.inner);
            Self::snapshot_locked(&inner)
        };
        self.build_status_async(snap).await
    }

    fn broadcast_status(&self, status: DaemonUpdateStatus) {
        (self.broadcast)(WsServerEvent::DaemonUpdateStatus {
            update: status,
            ts: now_ms(),
        });
    }

    fn trigger_restart_async(self: &Arc<Self>, staged_path: PathBuf, target_hash: String) {
        let mgr = Arc::clone(self);
        thread::spawn(move || {
            // Allow HTTP 202 and WebSocket `daemon_update_status` ("restarting") frames to flush.
            thread::sleep(RESTART_FLUSH_DELAY);

            let installed = match prepare_staged_update_for_restart(&staged_path, &target_hash) {
                Ok(p) => p,
                Err(err) => {
                    mgr.fail_restart(err);
                    return;
                }
            };

            spawn_rollback_watchdog(&mgr.host, mgr.port, &target_hash);

            let plan = RestartPlan {
                binary_path: installed,
                serve_args: mgr.serve_args(),
            };
            if let Some(tx) = lock_or_recover(&mgr.restart_tx).take() {
                let _ = tx.send(plan);
            }
        });
    }

    fn trigger_rollback_restart_async(self: &Arc<Self>) {
        let mgr = Arc::clone(self);
        thread::spawn(move || {
            thread::sleep(RESTART_FLUSH_DELAY);
            let restored = match prepare_rollback_for_restart() {
                Ok(p) => p,
                Err(err) => {
                    mgr.fail_restart(err);
                    return;
                }
            };
            let plan = RestartPlan {
                binary_path: restored,
                serve_args: mgr.serve_args(),
            };
            if let Some(tx) = lock_or_recover(&mgr.restart_tx).take() {
                let _ = tx.send(plan);
            }
        });
    }

    fn fail_restart(&self, message: String) {
        log_error(&format!("Self-update restart aborted: {message}"));
        let snap = {
            let mut inner = lock_or_recover(&self.inner);
            inner.phase = UpdatePhase::Error;
            inner.detail = None;
            inner.error = Some(message);
            inner.updated_at = now_ms();
            Self::snapshot_locked(&inner)
        };
        let status = self.build_status_blocking(snap);
        self.broadcast_status(status);
    }

    /// Triggered by `AgentRunner` whenever active turns drain to 0.
    pub fn on_runner_idle(self: &Arc<Self>) {
        let pending = {
            let inner = lock_or_recover(&self.inner);
            inner.phase == UpdatePhase::PendingRestart
        };
        if !pending || !self.runner.active_tab_ids().is_empty() {
            return;
        }
        let mgr = Arc::clone(self);
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            handle.spawn_blocking(move || mgr.complete_idle_transition_blocking());
        } else {
            thread::spawn(move || mgr.complete_idle_transition_blocking());
        }
    }

    fn complete_idle_transition_blocking(self: &Arc<Self>) {
        enum IdleCandidate {
            None,
            Rollback {
                generation: u64,
            },
            Update {
                generation: u64,
                staged_path: PathBuf,
                target_hash: String,
            },
        }

        enum IdleAction {
            None,
            BroadcastError(UpdateStateSnapshot),
            RestartUpdate(PathBuf, String, UpdateStateSnapshot),
            RestartRollback(UpdateStateSnapshot),
        }

        if !self.runner.active_tab_ids().is_empty() {
            return;
        }

        let candidate = {
            let inner = lock_or_recover(&self.inner);
            if inner.phase != UpdatePhase::PendingRestart {
                IdleCandidate::None
            } else if inner.pending_is_rollback {
                IdleCandidate::Rollback {
                    generation: inner.generation,
                }
            } else if let (Some(staged_path), Some(target_hash)) =
                (inner.staged_path.clone(), inner.target_build_hash.clone())
            {
                IdleCandidate::Update {
                    generation: inner.generation,
                    staged_path,
                    target_hash,
                }
            } else {
                IdleCandidate::None
            }
        };

        let action = match candidate {
            IdleCandidate::None => IdleAction::None,
            IdleCandidate::Rollback { generation } => {
                let prev_ready = is_executable_file(&prev_daemon_path());
                if !self.runner.active_tab_ids().is_empty() {
                    return;
                }
                let mut inner = lock_or_recover(&self.inner);
                if inner.phase != UpdatePhase::PendingRestart
                    || inner.generation != generation
                    || !inner.pending_is_rollback
                {
                    IdleAction::None
                } else if !prev_ready {
                    inner.phase = UpdatePhase::Error;
                    inner.pending_is_rollback = false;
                    inner.detail = None;
                    inner.error = Some("Previous daemon backup is missing".to_string());
                    inner.updated_at = now_ms();
                    IdleAction::BroadcastError(Self::snapshot_locked(&inner))
                } else {
                    inner.phase = UpdatePhase::Restarting;
                    inner.pending_is_rollback = false;
                    inner.detail = Some("Reverting to previous daemon...".to_string());
                    inner.error = None;
                    inner.updated_at = now_ms();
                    IdleAction::RestartRollback(Self::snapshot_locked(&inner))
                }
            }
            IdleCandidate::Update {
                generation,
                staged_path,
                target_hash,
            } => {
                let staged_ready = staged_path.is_file();
                if !self.runner.active_tab_ids().is_empty() {
                    return;
                }
                let mut inner = lock_or_recover(&self.inner);
                if inner.phase != UpdatePhase::PendingRestart
                    || inner.generation != generation
                    || inner.pending_is_rollback
                {
                    IdleAction::None
                } else if !staged_ready {
                    inner.phase = UpdatePhase::Error;
                    inner.detail = None;
                    inner.error = Some("Staged daemon binary is missing".to_string());
                    inner.updated_at = now_ms();
                    IdleAction::BroadcastError(Self::snapshot_locked(&inner))
                } else {
                    inner.phase = UpdatePhase::Restarting;
                    inner.detail = Some("Restarting daemon to apply update...".to_string());
                    inner.error = None;
                    inner.updated_at = now_ms();
                    IdleAction::RestartUpdate(
                        staged_path,
                        target_hash,
                        Self::snapshot_locked(&inner),
                    )
                }
            }
        };

        match action {
            IdleAction::None => {}
            IdleAction::BroadcastError(snap) => {
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
            }
            IdleAction::RestartUpdate(staged_path, target_hash, snap) => {
                log_info("All active turns completed; applying deferred daemon update");
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
                self.trigger_restart_async(staged_path, target_hash);
            }
            IdleAction::RestartRollback(snap) => {
                log_info("All active turns completed; applying deferred daemon rollback");
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
                self.trigger_rollback_restart_async();
            }
        }
    }

    /// Handles `POST /api/daemon/update`.
    /// Returns `(http_status, status)` on success.
    pub async fn start_update(
        self: &Arc<Self>,
        raw_version: Option<&str>,
        raw_expected_hash: Option<&str>,
        raw_when_busy: Option<&str>,
        force: bool,
    ) -> Result<(u16, DaemonUpdateStatus), ApiError> {
        if !is_self_update_supported() {
            return Err(ApiError::new(
                409,
                "self_update_disabled",
                "Self-update is disabled on this daemon",
            ));
        }

        let version_input = raw_version
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("latest");
        let version = validate_version_tag(version_input)
            .map_err(|e| ApiError::new(400, "invalid_version", e))?;

        let expected_hash = match raw_expected_hash.map(str::trim).filter(|s| !s.is_empty()) {
            Some(h) => Some(
                validate_build_hash(h)
                    .map_err(|e| ApiError::new(400, "invalid_expected_hash", e))?,
            ),
            None => None,
        };

        let when_busy = WhenBusy::parse(raw_when_busy)
            .map_err(|e| ApiError::new(400, "invalid_when_busy", e))?;

        // Check in-flight state and look for an already-staged pending update to force-apply.
        let (in_flight_snap, staged_candidate) = {
            let inner = lock_or_recover(&self.inner);
            if inner.phase.is_in_flight() {
                (Some(Self::snapshot_locked(&inner)), None)
            } else if inner.phase == UpdatePhase::PendingRestart
                && !inner.pending_is_rollback
                && when_busy == WhenBusy::Force
            {
                let version_matches = raw_version
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(|v| inner.target_version.as_deref() == Some(v))
                    .unwrap_or(true);
                let hash_matches = match (&expected_hash, &inner.target_build_hash) {
                    (Some(req_h), Some(cur_h)) => req_h.eq_ignore_ascii_case(cur_h),
                    (None, _) => true,
                    _ => false,
                };
                if version_matches && hash_matches {
                    if let (Some(staged_path), Some(target_hash)) =
                        (inner.staged_path.clone(), inner.target_build_hash.clone())
                    {
                        (None, Some((inner.generation, staged_path, target_hash)))
                    } else {
                        (None, None)
                    }
                } else {
                    (None, None)
                }
            } else {
                (None, None)
            }
        };

        if let Some(snap) = in_flight_snap {
            let st = self.build_status_async(snap).await;
            return Err(ApiError::new(
                409,
                "update_in_progress",
                "A daemon update is already in progress",
            )
            .with_extra(json!({ "status": st })));
        }

        if let Some((expected_gen, staged_path, target_hash)) = staged_candidate {
            let check_path = staged_path.clone();
            let exists = tokio::task::spawn_blocking(move || check_path.is_file())
                .await
                .unwrap_or(false);
            if exists {
                let committed = {
                    let mut inner = lock_or_recover(&self.inner);
                    if inner.phase == UpdatePhase::PendingRestart
                        && !inner.pending_is_rollback
                        && inner.generation == expected_gen
                    {
                        inner.phase = UpdatePhase::Restarting;
                        inner.when_busy = Some(WhenBusy::Force);
                        inner.detail =
                            Some("Restarting daemon to apply staged update...".to_string());
                        inner.error = None;
                        inner.updated_at = now_ms();
                        Some(Self::snapshot_locked(&inner))
                    } else {
                        None
                    }
                };
                if let Some(snap) = committed {
                    let _ = tokio::task::spawn_blocking(clear_last_error).await;
                    let immediate_status = self.build_status_async(snap).await;
                    self.broadcast_status(immediate_status.clone());
                    self.trigger_restart_async(staged_path, target_hash);
                    return Ok((202, immediate_status));
                }
            }
        }

        // Busy guard for `whenBusy == "reject"`.
        let active_tabs = self.runner.active_tab_ids();
        if when_busy == WhenBusy::Reject && !active_tabs.is_empty() {
            let st = self.status_async().await;
            return Err(ApiError::new(
                409,
                "busy",
                format!(
                    "Cannot update while {} agent turn(s) are active",
                    active_tabs.len()
                ),
            )
            .with_extra(json!({
                "activeTabIds": active_tabs,
                "activeTurnsCount": active_tabs.len(),
                "status": st,
            })));
        }

        // Fast-path up-to-date check when `expectedHash` already matches running daemon.
        if !force {
            if let Some(ref exp) = expected_hash {
                if exp.eq_ignore_ascii_case(&current_running_hash()) {
                    let (old_staged, snap) = {
                        let mut inner = lock_or_recover(&self.inner);
                        let old_staged = inner.staged_path.take();
                        inner.generation += 1;
                        inner.phase = UpdatePhase::UpToDate;
                        inner.target_version = Some(version);
                        inner.target_build_hash = Some(exp.clone());
                        inner.when_busy = Some(when_busy);
                        inner.pending_is_rollback = false;
                        inner.detail = Some("Daemon is already up to date".to_string());
                        inner.error = None;
                        inner.updated_at = now_ms();
                        (old_staged, Self::snapshot_locked(&inner))
                    };
                    let _ = tokio::task::spawn_blocking(move || {
                        if let Some(old) = old_staged {
                            let _ = fs::remove_file(old);
                        }
                        clear_last_error();
                    })
                    .await;
                    let st = self.build_status_async(snap).await;
                    self.broadcast_status(st.clone());
                    return Ok((200, st));
                }
            }
        }

        // Start background download/verify task.
        let transition = {
            let mut inner = lock_or_recover(&self.inner);
            if inner.phase.is_in_flight() {
                Err(Self::snapshot_locked(&inner))
            } else {
                let old_staged = inner.staged_path.take();
                inner.generation += 1;
                let gen = inner.generation;
                inner.phase = UpdatePhase::Checking;
                inner.target_version = Some(version.clone());
                inner.target_build_hash = expected_hash.clone();
                inner.when_busy = Some(when_busy);
                inner.pending_is_rollback = false;
                inner.detail = Some("Checking release checksum...".to_string());
                inner.error = None;
                inner.updated_at = now_ms();
                Ok((gen, old_staged, Self::snapshot_locked(&inner)))
            }
        };

        let (job_gen, old_staged, checking_snap) = match transition {
            Ok(v) => v,
            Err(snap) => {
                let st = self.build_status_async(snap).await;
                return Err(ApiError::new(
                    409,
                    "update_in_progress",
                    "A daemon update is already in progress",
                )
                .with_extra(json!({ "status": st })));
            }
        };

        let _ = tokio::task::spawn_blocking(move || {
            if let Some(old) = old_staged {
                let _ = fs::remove_file(old);
            }
            clear_last_error();
        })
        .await;

        let checking_status = self.build_status_async(checking_snap).await;
        self.broadcast_status(checking_status.clone());

        let mgr = Arc::clone(self);
        thread::spawn(move || {
            mgr.run_update_worker(job_gen, version, expected_hash, when_busy, force);
        });

        Ok((202, checking_status))
    }

    fn run_update_worker(
        self: &Arc<Self>,
        job_gen: u64,
        version: String,
        expected_hash: Option<String>,
        when_busy: WhenBusy,
        force: bool,
    ) {
        let mgr_phase = Arc::clone(self);
        let staged =
            match download_and_stage(&version, expected_hash.as_deref(), move |phase_str| {
                let (phase, detail) = match phase_str {
                    "checking" => (UpdatePhase::Checking, "Checking release checksum..."),
                    "downloading" => (UpdatePhase::Downloading, "Downloading daemon binary..."),
                    "verifying" => (
                        UpdatePhase::Verifying,
                        "Verifying SHA-256 and binary health...",
                    ),
                    _ => return,
                };
                let maybe_snap = {
                    let mut inner = lock_or_recover(&mgr_phase.inner);
                    if inner.generation != job_gen || inner.phase == phase {
                        None
                    } else {
                        inner.phase = phase;
                        inner.detail = Some(detail.to_string());
                        inner.updated_at = now_ms();
                        Some(Self::snapshot_locked(&inner))
                    }
                };
                if let Some(snap) = maybe_snap {
                    let st = mgr_phase.build_status_blocking(snap);
                    mgr_phase.broadcast_status(st);
                }
            }) {
                Ok(s) => s,
                Err(err) => {
                    let maybe_snap = {
                        let mut inner = lock_or_recover(&self.inner);
                        if inner.generation != job_gen {
                            None
                        } else {
                            inner.phase = UpdatePhase::Error;
                            inner.detail = None;
                            inner.error = Some(err);
                            inner.updated_at = now_ms();
                            Some(Self::snapshot_locked(&inner))
                        }
                    };
                    if let Some(snap) = maybe_snap {
                        let st = self.build_status_blocking(snap);
                        self.broadcast_status(st);
                    }
                    return;
                }
            };

        // Check if cancelled while downloading.
        let cancelled = {
            let inner = lock_or_recover(&self.inner);
            inner.generation != job_gen
        };
        if cancelled {
            let _ = fs::remove_file(&staged.staged_path);
            return;
        }

        // Check if already running the downloaded build hash.
        if !force
            && staged
                .build_hash
                .eq_ignore_ascii_case(&current_running_hash())
        {
            let _ = fs::remove_file(&staged.staged_path);
            let maybe_snap = {
                let mut inner = lock_or_recover(&self.inner);
                if inner.generation != job_gen {
                    None
                } else {
                    inner.phase = UpdatePhase::UpToDate;
                    inner.target_build_hash = Some(staged.build_hash);
                    inner.staged_path = None;
                    inner.detail = Some("Daemon is already up to date".to_string());
                    inner.error = None;
                    inner.updated_at = now_ms();
                    Some(Self::snapshot_locked(&inner))
                }
            };
            if let Some(snap) = maybe_snap {
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
            }
            return;
        }

        // Decide whether to restart immediately, defer, or reject.
        enum NextAction {
            RemoveOnly(PathBuf),
            BroadcastAfterRemove(PathBuf, UpdateStateSnapshot),
            RestartNow(PathBuf, String, UpdateStateSnapshot),
            DeferredCheckIdle(UpdateStateSnapshot),
        }

        let active_tabs = self.runner.active_tab_ids();
        let action = {
            let mut inner = lock_or_recover(&self.inner);
            if inner.generation != job_gen {
                NextAction::RemoveOnly(staged.staged_path)
            } else {
                inner.target_build_hash = Some(staged.build_hash.clone());
                if active_tabs.is_empty() || when_busy == WhenBusy::Force {
                    inner.phase = UpdatePhase::Restarting;
                    inner.staged_path = Some(staged.staged_path.clone());
                    inner.pending_is_rollback = false;
                    inner.detail = Some("Restarting daemon to apply update...".to_string());
                    inner.error = None;
                    inner.updated_at = now_ms();
                    let snap = Self::snapshot_locked(&inner);
                    NextAction::RestartNow(staged.staged_path, staged.build_hash, snap)
                } else if when_busy == WhenBusy::Reject {
                    inner.phase = UpdatePhase::Error;
                    inner.staged_path = None;
                    inner.pending_is_rollback = false;
                    inner.detail = None;
                    inner.error = Some(format!(
                        "Cannot restart while {} agent turn(s) are active",
                        active_tabs.len()
                    ));
                    inner.updated_at = now_ms();
                    let snap = Self::snapshot_locked(&inner);
                    NextAction::BroadcastAfterRemove(staged.staged_path, snap)
                } else {
                    inner.phase = UpdatePhase::PendingRestart;
                    inner.staged_path = Some(staged.staged_path);
                    inner.pending_is_rollback = false;
                    inner.detail = Some(format!(
                        "Update verified; waiting for {} active turn(s) to finish",
                        active_tabs.len()
                    ));
                    inner.error = None;
                    inner.updated_at = now_ms();
                    let snap = Self::snapshot_locked(&inner);
                    NextAction::DeferredCheckIdle(snap)
                }
            }
        };

        match action {
            NextAction::RemoveOnly(path) => {
                let _ = fs::remove_file(path);
            }
            NextAction::BroadcastAfterRemove(path, snap) => {
                let _ = fs::remove_file(path);
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
            }
            NextAction::RestartNow(staged_path, target_hash, snap) => {
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
                self.trigger_restart_async(staged_path, target_hash);
            }
            NextAction::DeferredCheckIdle(snap) => {
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
                // Close any race where the last active turn finished right as we transitioned.
                if self.runner.active_tab_ids().is_empty() {
                    self.on_runner_idle();
                }
            }
        }
    }

    /// Handles `DELETE /api/daemon/update`.
    pub async fn cancel_update(self: &Arc<Self>) -> Result<DaemonUpdateStatus, ApiError> {
        let (old_staged, snap) = {
            let mut inner = lock_or_recover(&self.inner);
            if inner.phase == UpdatePhase::Restarting {
                return Err(ApiError::new(
                    409,
                    "restart_in_progress",
                    "Cannot cancel update while daemon restart is already in progress",
                ));
            }
            inner.generation += 1;
            let old_staged = inner.staged_path.take();
            inner.phase = UpdatePhase::Idle;
            inner.target_version = None;
            inner.target_build_hash = None;
            inner.when_busy = None;
            inner.pending_is_rollback = false;
            inner.detail = None;
            inner.error = None;
            inner.updated_at = now_ms();
            (old_staged, Self::snapshot_locked(&inner))
        };
        let _ = tokio::task::spawn_blocking(move || {
            if let Some(staged) = old_staged {
                let _ = fs::remove_file(staged);
            }
            let _ = fs::remove_file(staged_daemon_path());
        })
        .await;
        let status = self.build_status_async(snap).await;
        self.broadcast_status(status.clone());
        Ok(status)
    }

    /// Handles `POST /api/daemon/rollback`.
    pub async fn start_rollback(
        self: &Arc<Self>,
        raw_when_busy: Option<&str>,
    ) -> Result<DaemonUpdateStatus, ApiError> {
        let when_busy = match raw_when_busy.map(str::trim).filter(|s| !s.is_empty()) {
            None => WhenBusy::Force,
            Some(v) => {
                WhenBusy::parse(Some(v)).map_err(|e| ApiError::new(400, "invalid_when_busy", e))?
            }
        };

        let (rollback_available, prev_hash) = tokio::task::spawn_blocking(rollback_status_snapshot)
            .await
            .unwrap_or((false, None));
        if !rollback_available {
            return Err(ApiError::new(
                409,
                "no_rollback_available",
                "No previous daemon backup is available for rollback",
            ));
        }

        let active_tabs = self.runner.active_tab_ids();
        if when_busy == WhenBusy::Reject && !active_tabs.is_empty() {
            let st = self.status_async().await;
            return Err(ApiError::new(
                409,
                "busy",
                format!(
                    "Cannot rollback while {} agent turn(s) are active",
                    active_tabs.len()
                ),
            )
            .with_extra(json!({
                "activeTabIds": active_tabs,
                "activeTurnsCount": active_tabs.len(),
                "status": st,
            })));
        }

        let active_now = self.runner.active_tab_ids();
        let transition = {
            let mut inner = lock_or_recover(&self.inner);
            if inner.phase.is_in_flight() {
                Err(Self::snapshot_locked(&inner))
            } else {
                let old_staged = inner.staged_path.take();
                inner.generation += 1;
                inner.target_version = Some("rollback".to_string());
                inner.target_build_hash = prev_hash;
                inner.when_busy = Some(when_busy);
                inner.error = None;
                inner.updated_at = now_ms();

                if when_busy == WhenBusy::Defer && !active_now.is_empty() {
                    inner.phase = UpdatePhase::PendingRestart;
                    inner.pending_is_rollback = true;
                    inner.detail = Some(format!(
                        "Rollback queued; waiting for {} active turn(s) to finish",
                        active_now.len()
                    ));
                    Ok((old_staged, Self::snapshot_locked(&inner), true))
                } else {
                    inner.phase = UpdatePhase::Restarting;
                    inner.pending_is_rollback = false;
                    inner.detail = Some("Reverting to previous daemon...".to_string());
                    Ok((old_staged, Self::snapshot_locked(&inner), false))
                }
            }
        };

        let (old_staged, snap, should_defer) = match transition {
            Ok(v) => v,
            Err(snap) => {
                let st = self.build_status_async(snap).await;
                return Err(ApiError::new(
                    409,
                    "update_in_progress",
                    "A daemon update or restart is already in progress",
                )
                .with_extra(json!({ "status": st })));
            }
        };

        let _ = tokio::task::spawn_blocking(move || {
            clear_last_error();
            if let Some(staged) = old_staged {
                let _ = fs::remove_file(staged);
            }
            let _ = fs::remove_file(staged_daemon_path());
        })
        .await;

        let status = self.build_status_async(snap).await;
        self.broadcast_status(status.clone());

        if should_defer {
            if self.runner.active_tab_ids().is_empty() {
                self.on_runner_idle();
            }
        } else {
            self.trigger_rollback_restart_async();
        }

        Ok(status)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lock_env() -> std::sync::MutexGuard<'static, ()> {
        crate::failpoint::env_lock()
    }

    fn make_temp_dir(prefix: &str) -> PathBuf {
        let dir = env::temp_dir().join(format!(
            "{prefix}-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn write_fake_daemon_script(path: &Path, hash: &str, version: &str) {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).unwrap();
        }
        let script = format!(
            "#!/bin/sh\nif [ \"$1\" = \"version\" ] && [ \"$2\" = \"--hash-only\" ]; then\n  echo \"{hash}\"\n  exit 0\nfi\nif [ \"$1\" = \"version\" ]; then\n  echo \"{version} {hash}\"\n  exit 0\nfi\nexit 0\n"
        );
        write_atomic_file(path, script.as_bytes(), 0o755).unwrap();
    }

    #[test]
    fn validate_version_tag_accepts_valid_and_rejects_malicious() {
        assert_eq!(validate_version_tag("latest").unwrap(), "latest");
        assert_eq!(validate_version_tag("  latest  ").unwrap(), "latest");
        assert_eq!(
            validate_version_tag("v0.3.42-abcdef1").unwrap(),
            "v0.3.42-abcdef1"
        );
        assert_eq!(
            validate_version_tag("v0.3.123-0123456789abcdef0123456789abcdef01234567-preview")
                .unwrap(),
            "v0.3.123-0123456789abcdef0123456789abcdef01234567-preview"
        );

        for bad in [
            "",
            "   ",
            "v0.3.1",
            "v0.3.1-abc",
            "v0.3.1-ABCDEF1",
            "v0.3.1-abcdef1-beta",
            "../v0.3.1-abcdef1",
            "v0.3.1-abcdef1/evil",
            "https://evil.example/bin",
            "v0.3.1-abcdef1?foo=bar",
            "v0.3.1-abcdef1;rm -rf /",
        ] {
            assert!(
                validate_version_tag(bad).is_err(),
                "expected tag '{bad}' to be rejected"
            );
        }
    }

    #[test]
    fn resolve_release_urls_builds_github_and_enforces_https() {
        let latest =
            resolve_release_urls_with_base("latest", "agentsterm-daemon-linux-x86_64", None, false)
                .unwrap();
        assert_eq!(
            latest.bin_url,
            "https://github.com/AppEvol/agents-term/releases/latest/download/agentsterm-daemon-linux-x86_64"
        );
        assert_eq!(
            latest.sha_url,
            "https://github.com/AppEvol/agents-term/releases/latest/download/agentsterm-daemon-linux-x86_64.sha256"
        );
        assert_eq!(
            latest.sig_url,
            "https://github.com/AppEvol/agents-term/releases/latest/download/agentsterm-daemon-linux-x86_64.sha256.sig"
        );
        assert!(!latest.is_custom_loopback_http);

        let tag = resolve_release_urls_with_base(
            "v0.3.99-1234abc-preview",
            "agentsterm-daemon-linux-aarch64",
            None,
            false,
        )
        .unwrap();
        assert_eq!(
            tag.bin_url,
            "https://github.com/AppEvol/agents-term/releases/download/v0.3.99-1234abc-preview/agentsterm-daemon-linux-aarch64"
        );
        assert_eq!(
            tag.sig_url,
            "https://github.com/AppEvol/agents-term/releases/download/v0.3.99-1234abc-preview/agentsterm-daemon-linux-aarch64.sha256.sig"
        );

        // Plain HTTP is rejected by default even for loopback.
        assert!(resolve_release_urls_with_base(
            "v0.3.99-1234abc",
            "agentsterm-daemon-linux-x86_64",
            Some("http://127.0.0.1:18080/"),
            false,
        )
        .is_err());

        // Loopback HTTP is accepted only with the explicit test opt-in.
        let loopback = resolve_release_urls_with_base(
            "v0.3.99-1234abc",
            "agentsterm-daemon-linux-x86_64",
            Some("http://127.0.0.1:18080/"),
            true,
        )
        .unwrap();
        assert_eq!(
            loopback.bin_url,
            "http://127.0.0.1:18080/agentsterm-daemon-linux-x86_64"
        );
        assert_eq!(
            loopback.sha_url,
            "http://127.0.0.1:18080/agentsterm-daemon-linux-x86_64.sha256"
        );
        assert_eq!(
            loopback.sig_url,
            "http://127.0.0.1:18080/agentsterm-daemon-linux-x86_64.sha256.sig"
        );
        assert!(loopback.is_custom_loopback_http);

        // IPv6 loopback and localhost also work with opt-in.
        assert!(validate_release_base_url("http://[::1]:18080/rel", true).is_ok());
        assert!(validate_release_base_url("http://localhost:8080", true).is_ok());

        // Non-loopback HTTP, userinfo tricks, non-HTTPS schemes, and flag injection are rejected
        // even when allow_insecure_http is true.
        for bad in [
            "http://example.com/releases",
            "http://127.0.0.1.evil.com/releases",
            "http://127.0.0.1:80@evil.com/releases",
            "http://localhost@evil.com/releases",
            "http://[::1]@evil.com/releases",
            "http://127.0.0.1:0/releases",
            "https://user@evil.com/releases",
            "file:///tmp/releases",
            "ftp://example.com/releases",
            "--output=/tmp/evil",
            "https://example.com/has space",
            "https://example.com/releases?foo=bar",
            "https://example.com/releases#frag",
            "",
        ] {
            assert!(
                validate_release_base_url(bad, true).is_err(),
                "expected base URL '{bad}' to be rejected"
            );
        }
    }

    #[test]
    fn ed25519_signature_and_key_resolution_enforcement() {
        use ed25519_dalek::{Signer, SigningKey};

        // Compiled-in production public key must always parse cleanly.
        let prod_key = resolve_release_verifying_key(false, None).unwrap();

        // Generate a deterministic test keypair.
        let signing_key = SigningKey::from_bytes(&[7u8; 32]);
        let verifying_key = signing_key.verifying_key();
        let mut spki = Vec::with_capacity(44);
        spki.extend_from_slice(&ED25519_SPKI_PREFIX);
        spki.extend_from_slice(verifying_key.as_bytes());
        let spki_b64 = base64::engine::general_purpose::STANDARD.encode(&spki);
        let pem = format!("-----BEGIN PUBLIC KEY-----\n{spki_b64}\n-----END PUBLIC KEY-----\n");

        // Test pubkey override is forbidden on HTTPS / production URLs.
        assert!(resolve_release_verifying_key(false, Some(&spki_b64)).is_err());
        // Allowed only in custom loopback HTTP test mode.
        assert_eq!(
            resolve_release_verifying_key(true, Some(&spki_b64)).unwrap(),
            verifying_key
        );
        assert_eq!(parse_ed25519_public_key(&pem).unwrap(), verifying_key);

        let sha_bytes =
            b"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  agentsterm-daemon-linux-x86_64\n";
        let mut payload = Vec::new();
        payload.extend_from_slice(RELEASE_SIGNATURE_DOMAIN_PREFIX);
        payload.extend_from_slice(sha_bytes);
        let sig = signing_key.sign(&payload);
        let sig_b64 = format!(
            "{}\n",
            base64::engine::general_purpose::STANDARD.encode(sig.to_bytes())
        );

        assert!(verify_sha256_signature(sha_bytes, &sig_b64, &verifying_key).is_ok());
        // Wrong key fails.
        assert!(verify_sha256_signature(sha_bytes, &sig_b64, &prod_key).is_err());
        // Tampered checksum fails.
        let tampered =
            b"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb  agentsterm-daemon-linux-x86_64\n";
        assert!(verify_sha256_signature(tampered, &sig_b64, &verifying_key).is_err());
        // Missing domain prefix (raw signature over sha_bytes alone) fails.
        let raw_sig = signing_key.sign(sha_bytes);
        let raw_sig_b64 = base64::engine::general_purpose::STANDARD.encode(raw_sig.to_bytes());
        assert!(verify_sha256_signature(sha_bytes, &raw_sig_b64, &verifying_key).is_err());
        // Empty or truncated signature fails.
        assert!(verify_sha256_signature(sha_bytes, "", &verifying_key).is_err());
        assert!(verify_sha256_signature(sha_bytes, "AAAA", &verifying_key).is_err());
    }

    #[test]
    fn verify_staged_binary_inspects_bytes_without_chmod_or_execution() {
        let dir = make_temp_dir("agentsterm-no-exec-verify");
        let sentinel = dir.join("pwned");
        let expected = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        let wrong = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

        // Malicious script that would create a sentinel file and print the expected hash if executed.
        let malicious = dir.join("malicious-daemon");
        let script = format!(
            "#!/bin/sh\n# AGENTSTERM_BUILD_HASH_V1:{wrong}:END\ntouch \"{}\"\necho \"{expected}\"\n",
            sentinel.display()
        );
        fs::write(&malicious, script.as_bytes()).unwrap();
        fs::set_permissions(&malicious, fs::Permissions::from_mode(0o600)).unwrap();

        let err = verify_staged_binary(&malicious, Some(expected)).unwrap_err();
        assert!(err.contains("does not match expected hash"), "err: {err}");
        assert!(
            !sentinel.exists(),
            "downloaded binary MUST NEVER be executed during verification"
        );
        let mode = fs::metadata(&malicious).unwrap().permissions().mode() & 0o777;
        assert_eq!(
            mode, 0o600,
            "downloaded binary MUST NOT be chmod +x during verification"
        );

        // Matching embedded marker succeeds without executing or chmod +x.
        let matching = dir.join("matching-daemon");
        let matching_script = format!(
            "#!/bin/sh\n# AGENTSTERM_BUILD_HASH_V1:{expected}:END\ntouch \"{}\"\n",
            sentinel.display()
        );
        fs::write(&matching, matching_script.as_bytes()).unwrap();
        fs::set_permissions(&matching, fs::Permissions::from_mode(0o600)).unwrap();

        assert_eq!(
            verify_staged_binary(&matching, Some(expected)).unwrap(),
            expected
        );
        assert!(
            !sentinel.exists(),
            "matching binary MUST NOT be executed during verify"
        );
        assert_eq!(
            fs::metadata(&matching).unwrap().permissions().mode() & 0o777,
            0o600
        );

        // Missing or conflicting markers are rejected.
        let no_marker = dir.join("no-marker");
        fs::write(&no_marker, b"#!/bin/sh\necho hi\n").unwrap();
        assert!(verify_staged_binary(&no_marker, None).is_err());

        let conflicting = dir.join("conflicting");
        fs::write(
            &conflicting,
            format!(
                "AGENTSTERM_BUILD_HASH_V1:{expected}:END\nAGENTSTERM_BUILD_HASH_V1:{wrong}:END\n"
            ),
        )
        .unwrap();
        assert!(verify_staged_binary(&conflicting, None).is_err());

        // Real compiled test binary embeds its own BUILD_HASH marker cleanly.
        let self_bytes = fs::read(env::current_exe().unwrap()).unwrap();
        assert_eq!(
            extract_embedded_build_hash_from_bytes(&self_bytes).unwrap(),
            BUILD_HASH
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn sha256_parsing_and_file_hashing() {
        let dir = make_temp_dir("agentsterm-sha256-unit");
        let file = dir.join("payload.bin");
        fs::write(&file, b"hello agentsterm\n").unwrap();
        let digest = compute_file_sha256(&file).unwrap();
        assert_eq!(digest.len(), 64);

        let parsed = parse_sha256_file_for_asset(
            &format!(
                "  {}  agentsterm-daemon-linux-x86_64\n",
                digest.to_uppercase()
            ),
            Some("agentsterm-daemon-linux-x86_64"),
        )
        .unwrap();
        assert_eq!(parsed, digest);

        // Mismatched asset filename, missing filename, or extra lines must fail.
        assert!(parse_sha256_file_for_asset(
            &format!("{digest}  agentsterm-daemon-linux-aarch64\n"),
            Some("agentsterm-daemon-linux-x86_64"),
        )
        .is_err());
        assert!(parse_sha256_file_for_asset(
            &format!("{digest}\n"),
            Some("agentsterm-daemon-linux-x86_64")
        )
        .is_err());
        assert!(parse_sha256_file_for_asset(
            &format!("{digest}  agentsterm-daemon-linux-x86_64\n{digest}  extra\n"),
            Some("agentsterm-daemon-linux-x86_64"),
        )
        .is_err());

        assert!(parse_sha256_file("").is_err());
        assert!(parse_sha256_file("not-a-sha256  file").is_err());
        assert!(parse_sha256_file("deadbeef  file").is_err());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn anti_clobber_prev_backup_preserves_known_good_binary() {
        let _guard = lock_env();
        let tmp_home = make_temp_dir("agentsterm-anticlobber");
        let prev_env = env::var("AGENTSTERM_HOME").ok();
        env::set_var("AGENTSTERM_HOME", &tmp_home);

        let hash_v1 = "1111111111111111111111111111111111111111";
        let hash_v2 = "2222222222222222222222222222222222222222";
        let hash_v3 = "3333333333333333333333333333333333333333";

        // Install healthy v1.
        write_fake_daemon_script(&installed_daemon_path(), hash_v1, "0.3.0");

        // Replacing v1 with the same hash must NOT create/clobber .prev.
        backup_current_binary_if_healthy(hash_v1).unwrap();
        assert!(!prev_daemon_path().exists());

        // Replacing healthy v1 with v2 saves v1 to .prev + update-prev.json.
        backup_current_binary_if_healthy(hash_v2).unwrap();
        assert!(prev_daemon_path().is_file());
        assert_eq!(query_binary_hash(&prev_daemon_path()).unwrap(), hash_v1);
        assert_eq!(read_prev_meta().unwrap().build_hash, hash_v1);

        // Simulate v2 installed while update-pending.json is still present (unconfirmed):
        // attempting another backup must NOT clobber .prev (must keep v1!).
        write_fake_daemon_script(&installed_daemon_path(), hash_v2, "0.3.1");
        write_pending_update(&PendingUpdate {
            target_hash: hash_v2.to_string(),
            previous_hash: Some(hash_v1.to_string()),
            started_at: now_ms(),
            attempts: 1,
        })
        .unwrap();
        backup_current_binary_if_healthy(hash_v3).unwrap();
        assert_eq!(query_binary_hash(&prev_daemon_path()).unwrap(), hash_v1);
        assert_eq!(read_prev_meta().unwrap().build_hash, hash_v1);

        // Once update-pending.json is cleared (v2 confirmed healthy), updating to v3 saves v2 to .prev.
        clear_pending_update();
        backup_current_binary_if_healthy(hash_v3).unwrap();
        assert_eq!(query_binary_hash(&prev_daemon_path()).unwrap(), hash_v2);
        assert_eq!(read_prev_meta().unwrap().build_hash, hash_v2);

        match prev_env {
            Some(v) => env::set_var("AGENTSTERM_HOME", v),
            None => env::remove_var("AGENTSTERM_HOME"),
        }
        let _ = fs::remove_dir_all(&tmp_home);
    }

    #[test]
    fn repeated_atomic_copy_or_link_same_inode_leaves_no_temp_files() {
        let dir = make_temp_dir("agentsterm-hardlink-repeat");
        let src = dir.join("agentsterm-daemon.prev");
        let dest = dir.join("agentsterm-daemon");
        fs::write(&src, b"#!/bin/sh\necho ok\n").unwrap();
        fs::set_permissions(&src, fs::Permissions::from_mode(0o755)).unwrap();

        atomic_copy_or_link(&src, &dest, 0o755).unwrap();
        atomic_copy_or_link(&src, &dest, 0o755).unwrap();

        let entries: Vec<String> = fs::read_dir(&dir)
            .unwrap()
            .flatten()
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        assert!(
            !entries.iter().any(|n| n.contains(".tmp.")),
            "unexpected leaked temp files: {entries:?}"
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn run_command_with_timeout_enforces_timeout_without_pipe_deadlock() {
        let mut cmd = Command::new("sh");
        cmd.args(["-c", "head -c 131072 /dev/zero | tr '\\0' 'x'; sleep 30"]);
        let started = Instant::now();
        let err = run_command_with_timeout(cmd, Duration::from_millis(250), "testing timeout")
            .unwrap_err();
        assert!(err.contains("Timed out"), "unexpected error: {err}");
        assert!(
            started.elapsed() < Duration::from_secs(5),
            "timeout took too long: {:?}",
            started.elapsed()
        );
    }
}

#[cfg(test)]
#[path = "update_crash_tests.rs"]
mod crash_tests;
