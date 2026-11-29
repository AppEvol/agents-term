//! Per-tab self-contained HTML artifacts and `agentsterm-daemon artifact` CLI.
//!
//! Artifacts are stored under `$AGENTSTERM_HOME/agents_tabs/<tabId>/artifacts/`
//! as `<artifactId>.html` (raw UTF-8 HTML, mode `0600`) and `<artifactId>.json`
//! (metadata, mode `0600`). Agents register artifacts through the daemon's HTTP
//! API (directly or via `agentsterm-daemon artifact create`) so the single-writer
//! invariant on `$HOME/.agents-term/` is preserved.

use regex::Regex;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::env;
use std::fs;
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};
use tokio::io::AsyncWriteExt;

use crate::config::{
    config_path, enriched_path, ensure_dir_0700, home_dir, resolve_binary, tab_artifacts_dir,
    write_atomic_file,
};
use crate::http_client::http_request;
use crate::util::{now_ms, rand_hex};

/// Maximum raw UTF-8 HTML payload size (2 MiB).
pub const MAX_ARTIFACT_BYTES: usize = 2 * 1024 * 1024;
/// Maximum number of artifacts stored per tab.
pub const MAX_ARTIFACTS_PER_TAB: usize = 50;
/// HTTP body limit for `POST /api/tabs/:id/artifacts` (allows JSON string escaping overhead).
pub const MAX_ARTIFACT_REQUEST_BODY: usize = MAX_ARTIFACT_BYTES * 2 + 64 * 1024;
pub const ARTIFACT_MIME_TYPE: &str = "text/html";
const MAX_TITLE_CHARS: usize = 120;
const DEFAULT_ARTIFACT_TITLE: &str = "HTML Artifact";
const GH_AUTH_CACHE_TTL: Duration = Duration::from_secs(30);
const GH_AUTH_TIMEOUT: Duration = Duration::from_secs(10);
const GH_PUBLISH_TIMEOUT: Duration = Duration::from_secs(30);

const EXIT_USAGE: i32 = 1;
const EXIT_DAEMON: i32 = 2;

#[derive(Debug, PartialEq, Eq)]
pub enum ArtifactError {
    Empty,
    TooLarge,
    LimitReached,
    NotFound,
    InvalidTab,
    Io(String),
}

#[derive(Debug, PartialEq, Eq)]
pub enum PublishGistError {
    NotFound,
    GhNotInstalled,
    GhNotAuthenticated,
    Failed(String),
}

pub fn is_safe_artifact_id(id: &str) -> bool {
    id.strip_prefix("art_")
        .map(|hex| !hex.is_empty() && hex.len() <= 64 && hex.bytes().all(|b| b.is_ascii_hexdigit()))
        .unwrap_or(false)
}

pub fn is_valid_gist_id(id: &str) -> bool {
    (10..=64).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_hexdigit())
}

fn title_tag_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?is)<title(?:\s[^>]*)?>(.*?)</title>").unwrap())
}

fn decode_basic_entities(raw: &str) -> String {
    raw.replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
}

fn normalize_title(raw: &str) -> Option<String> {
    let collapsed: String = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    let trimmed = collapsed.trim();
    if trimmed.is_empty() {
        return None;
    }
    let truncated: String = trimmed.chars().take(MAX_TITLE_CHARS).collect();
    Some(truncated.trim().to_string()).filter(|s| !s.is_empty())
}

/// Extracts and cleans the first `<title>...</title>` element from HTML, if present.
pub fn extract_html_title(html: &str) -> Option<String> {
    let caps = title_tag_re().captures(html)?;
    let inner = caps.get(1)?.as_str();
    let decoded = decode_basic_entities(inner);
    normalize_title(&decoded)
}

/// Resolves an artifact title from an optional explicit title, falling back to `<title>` and
/// finally `"HTML Artifact"`.
pub fn resolve_artifact_title(explicit: Option<&str>, html: &str) -> String {
    explicit
        .and_then(normalize_title)
        .or_else(|| extract_html_title(html))
        .unwrap_or_else(|| DEFAULT_ARTIFACT_TITLE.to_string())
}

/// Produces an ASCII-safe `.html` filename suitable for `Content-Disposition` and Gist uploads.
pub fn artifact_filename(title: &str, artifact_id: &str) -> String {
    let mut slug = String::new();
    let mut prev_dash = false;
    for ch in title.chars() {
        if ch.is_ascii_alphanumeric() {
            slug.push(ch.to_ascii_lowercase());
            prev_dash = false;
        } else if !slug.is_empty() && !prev_dash {
            slug.push('-');
            prev_dash = true;
        }
        if slug.len() >= 48 {
            break;
        }
    }
    let trimmed = slug.trim_matches('-');
    let base = if trimmed.is_empty() {
        artifact_id
    } else {
        trimmed
    };
    format!("{base}.html")
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(64);
    for b in digest {
        use std::fmt::Write as _;
        let _ = write!(&mut out, "{b:02x}");
    }
    out
}

fn artifact_paths(dir: &Path, artifact_id: &str) -> (PathBuf, PathBuf) {
    (
        dir.join(format!("{artifact_id}.html")),
        dir.join(format!("{artifact_id}.json")),
    )
}

fn count_artifacts_in(dir: &Path) -> usize {
    let Ok(entries) = fs::read_dir(dir) else {
        return 0;
    };
    entries
        .flatten()
        .filter(|entry| {
            let path = entry.path();
            path.extension().and_then(|e| e.to_str()) == Some("json")
                && path
                    .file_stem()
                    .and_then(|s| s.to_str())
                    .map(is_safe_artifact_id)
                    .unwrap_or(false)
        })
        .count()
}

/// Stores a new HTML artifact in `dir` and returns its persisted metadata JSON.
pub fn create_artifact_in(
    dir: &Path,
    tab_id: &str,
    html: &str,
    title: Option<&str>,
    message_id: Option<&str>,
) -> Result<Value, ArtifactError> {
    if html.trim().is_empty() {
        return Err(ArtifactError::Empty);
    }
    if html.len() > MAX_ARTIFACT_BYTES {
        return Err(ArtifactError::TooLarge);
    }
    ensure_dir_0700(dir).map_err(|e| ArtifactError::Io(e.to_string()))?;
    if count_artifacts_in(dir) >= MAX_ARTIFACTS_PER_TAB {
        return Err(ArtifactError::LimitReached);
    }

    let mut id = format!("art_{}", rand_hex(8));
    for _ in 0..8 {
        let (html_path, meta_path) = artifact_paths(dir, &id);
        if !html_path.exists() && !meta_path.exists() {
            break;
        }
        id = format!("art_{}", rand_hex(8));
    }

    let (html_path, meta_path) = artifact_paths(dir, &id);
    let resolved_title = resolve_artifact_title(title, html);
    let clean_msg_id = message_id
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let bytes = html.as_bytes();
    let meta = json!({
        "id": id,
        "tabId": tab_id,
        "messageId": clean_msg_id,
        "title": resolved_title,
        "mimeType": ARTIFACT_MIME_TYPE,
        "bytes": bytes.len() as u64,
        "sha256": sha256_hex(bytes),
        "createdAt": now_ms(),
        "gistId": Value::Null,
        "gistUrl": Value::Null,
    });

    write_atomic_file(&html_path, bytes, 0o600).map_err(|e| ArtifactError::Io(e.to_string()))?;
    let mut meta_bytes =
        serde_json::to_vec_pretty(&meta).map_err(|e| ArtifactError::Io(e.to_string()))?;
    meta_bytes.push(b'\n');
    if let Err(err) = write_atomic_file(&meta_path, &meta_bytes, 0o600) {
        let _ = fs::remove_file(&html_path);
        return Err(ArtifactError::Io(err.to_string()));
    }
    Ok(meta)
}

/// Stores a new HTML artifact under `$AGENTSTERM_HOME/agents_tabs/<tabId>/artifacts/`.
pub fn create_artifact(
    tab_id: &str,
    html: &str,
    title: Option<&str>,
    message_id: Option<&str>,
) -> Result<Value, ArtifactError> {
    let dir = tab_artifacts_dir(tab_id).ok_or(ArtifactError::InvalidTab)?;
    create_artifact_in(&dir, tab_id, html, title, message_id)
}

/// Loads metadata for a single artifact in `dir`, verifying its backing `.html` file exists.
pub fn get_artifact_in(dir: &Path, artifact_id: &str) -> Option<Value> {
    if !is_safe_artifact_id(artifact_id) {
        return None;
    }
    let (html_path, meta_path) = artifact_paths(dir, artifact_id);
    if !fs::metadata(&html_path)
        .map(|m| m.is_file())
        .unwrap_or(false)
    {
        return None;
    }
    let raw = fs::read_to_string(&meta_path).ok()?;
    let val: Value = serde_json::from_str(&raw).ok()?;
    if val.get("id").and_then(Value::as_str) != Some(artifact_id) {
        return None;
    }
    Some(val)
}

pub fn get_artifact(tab_id: &str, artifact_id: &str) -> Option<Value> {
    let dir = tab_artifacts_dir(tab_id)?;
    get_artifact_in(&dir, artifact_id)
}

/// Lists all valid artifacts in `dir`, ordered oldest-to-newest by `(createdAt, id)`.
pub fn list_artifacts_in(dir: &Path) -> Vec<Value> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut items = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("json") {
            continue;
        }
        let Some(id) = path.file_stem().and_then(|s| s.to_str()) else {
            continue;
        };
        if let Some(meta) = get_artifact_in(dir, id) {
            items.push(meta);
        }
    }
    items.sort_by(|a, b| {
        let ca = a.get("createdAt").and_then(Value::as_i64).unwrap_or(0);
        let cb = b.get("createdAt").and_then(Value::as_i64).unwrap_or(0);
        let ia = a.get("id").and_then(Value::as_str).unwrap_or("");
        let ib = b.get("id").and_then(Value::as_str).unwrap_or("");
        ca.cmp(&cb).then_with(|| ia.cmp(ib))
    });
    items
}

pub fn list_artifacts(tab_id: &str) -> Vec<Value> {
    let Some(dir) = tab_artifacts_dir(tab_id) else {
        return Vec::new();
    };
    list_artifacts_in(&dir)
}

/// Loads metadata and raw UTF-8 HTML bytes for an artifact in `dir`.
pub fn read_artifact_content_in(dir: &Path, artifact_id: &str) -> Option<(Value, Vec<u8>)> {
    let meta = get_artifact_in(dir, artifact_id)?;
    let (html_path, _) = artifact_paths(dir, artifact_id);
    let bytes = fs::read(&html_path).ok()?;
    Some((meta, bytes))
}

pub fn read_artifact_content(tab_id: &str, artifact_id: &str) -> Option<(Value, Vec<u8>)> {
    let dir = tab_artifacts_dir(tab_id)?;
    read_artifact_content_in(&dir, artifact_id)
}

/// Atomically updates an artifact's persisted `gistId` and `gistUrl`.
pub fn update_artifact_gist_in(
    dir: &Path,
    artifact_id: &str,
    gist_id: &str,
    gist_url: &str,
) -> Result<Value, ArtifactError> {
    let mut meta = get_artifact_in(dir, artifact_id).ok_or(ArtifactError::NotFound)?;
    if let Some(obj) = meta.as_object_mut() {
        obj.insert("gistId".into(), json!(gist_id));
        obj.insert("gistUrl".into(), json!(gist_url));
    }
    let (_, meta_path) = artifact_paths(dir, artifact_id);
    let mut meta_bytes =
        serde_json::to_vec_pretty(&meta).map_err(|e| ArtifactError::Io(e.to_string()))?;
    meta_bytes.push(b'\n');
    write_atomic_file(&meta_path, &meta_bytes, 0o600)
        .map_err(|e| ArtifactError::Io(e.to_string()))?;
    Ok(meta)
}

/// Parses a GitHub Gist URL printed by `gh gist create` and validates the gist ID.
pub fn parse_gist_url(stdout: &str) -> Option<(String, String)> {
    for line in stdout.lines() {
        for token in line.split_whitespace() {
            let cleaned = token.trim_matches(|c: char| matches!(c, '"' | '\'' | '<' | '>' | ','));
            let Some(rest) = cleaned.strip_prefix("https://gist.github.com/") else {
                continue;
            };
            let without_query = rest
                .split(['?', '#'])
                .next()
                .unwrap_or("")
                .trim_end_matches('/');
            let candidate_id = without_query.rsplit('/').next().unwrap_or("");
            if is_valid_gist_id(candidate_id) {
                let normalized_url = format!("https://gist.github.com/{without_query}");
                return Some((candidate_id.to_string(), normalized_url));
            }
        }
    }
    None
}

struct GhAuthCache {
    at: Option<Instant>,
    available: bool,
}

fn gh_auth_cache() -> &'static Mutex<GhAuthCache> {
    static CACHE: OnceLock<Mutex<GhAuthCache>> = OnceLock::new();
    CACHE.get_or_init(|| {
        Mutex::new(GhAuthCache {
            at: None,
            available: false,
        })
    })
}

fn check_gh_authenticated_uncached() -> bool {
    let Some(gh_bin) = resolve_binary("gh") else {
        return false;
    };
    let output = Command::new(&gh_bin)
        .args(["auth", "token"])
        .env("PATH", enriched_path())
        .env("GH_PROMPT_DISABLED", "1")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .output();
    match output {
        Ok(out) => out.status.success() && out.stdout.iter().any(|b| !b.is_ascii_whitespace()),
        Err(_) => false,
    }
}

/// Reports whether `gh` is installed and authenticated on the VM (cached for 30 seconds).
/// Never stores or logs the returned token.
pub fn gist_publish_available(use_cache: bool) -> bool {
    if use_cache {
        if let Ok(guard) = gh_auth_cache().lock() {
            if let Some(at) = guard.at {
                if at.elapsed() < GH_AUTH_CACHE_TTL {
                    return guard.available;
                }
            }
        }
    }
    let available = check_gh_authenticated_uncached();
    if let Ok(mut guard) = gh_auth_cache().lock() {
        guard.at = Some(Instant::now());
        guard.available = available;
    }
    available
}

/// Publishes an artifact's HTML as a Secret Gist via `gh gist create` (never `--public`).
///
/// Returns `(metadata, already_published)`. If the artifact already has a `gistId`/`gistUrl`
/// and `force` is false, returns the existing metadata without calling `gh`.
pub async fn publish_artifact_to_gist(
    tab_id: &str,
    artifact_id: &str,
    force: bool,
) -> Result<(Value, bool), PublishGistError> {
    let Some(dir) = tab_artifacts_dir(tab_id) else {
        return Err(PublishGistError::NotFound);
    };
    let gh_bin = resolve_binary("gh");
    publish_artifact_to_gist_in(&dir, artifact_id, force, gh_bin.as_deref()).await
}

pub async fn publish_artifact_to_gist_in(
    dir: &Path,
    artifact_id: &str,
    force: bool,
    gh_bin: Option<&str>,
) -> Result<(Value, bool), PublishGistError> {
    publish_artifact_to_gist_with_timeout(dir, artifact_id, force, gh_bin, GH_PUBLISH_TIMEOUT).await
}

async fn publish_artifact_to_gist_with_timeout(
    dir: &Path,
    artifact_id: &str,
    force: bool,
    gh_bin: Option<&str>,
    publish_timeout: Duration,
) -> Result<(Value, bool), PublishGistError> {
    let dir_owned = dir.to_path_buf();
    let artifact_id_owned = artifact_id.to_string();
    let loaded = tokio::task::spawn_blocking(move || {
        read_artifact_content_in(&dir_owned, &artifact_id_owned)
    })
    .await
    .ok()
    .flatten();
    let Some((meta, html_bytes)) = loaded else {
        return Err(PublishGistError::NotFound);
    };

    if !force {
        let existing_id = meta.get("gistId").and_then(Value::as_str).unwrap_or("");
        let existing_url = meta.get("gistUrl").and_then(Value::as_str).unwrap_or("");
        if is_valid_gist_id(existing_id) && !existing_url.trim().is_empty() {
            return Ok((meta, true));
        }
    }

    let Some(gh_bin) = gh_bin.filter(|s| !s.trim().is_empty()) else {
        return Err(PublishGistError::GhNotInstalled);
    };

    let auth_check = tokio::time::timeout(
        GH_AUTH_TIMEOUT,
        tokio::process::Command::new(gh_bin)
            .args(["auth", "token"])
            .env("PATH", enriched_path())
            .env("GH_PROMPT_DISABLED", "1")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .output(),
    )
    .await;
    let is_authed = match auth_check {
        Ok(Ok(out)) => out.status.success() && out.stdout.iter().any(|b| !b.is_ascii_whitespace()),
        _ => false,
    };
    if !is_authed {
        if let Ok(mut guard) = gh_auth_cache().lock() {
            guard.at = Some(Instant::now());
            guard.available = false;
        }
        return Err(PublishGistError::GhNotAuthenticated);
    }

    let title = meta
        .get("title")
        .and_then(Value::as_str)
        .unwrap_or(DEFAULT_ARTIFACT_TITLE)
        .to_string();
    let filename = artifact_filename(&title, artifact_id);
    let desc_arg = format!("--desc={title}");
    let filename_arg = format!("--filename={filename}");

    let mut child = tokio::process::Command::new(gh_bin)
        .args(["gist", "create", &desc_arg, &filename_arg, "-"])
        .env("PATH", enriched_path())
        .env("GH_PROMPT_DISABLED", "1")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .map_err(|e| PublishGistError::Failed(format!("Failed to start gh CLI: {e}")))?;

    let stdin = child.stdin.take();
    let output = tokio::time::timeout(publish_timeout, async {
        let write_fut = async move {
            if let Some(mut stdin) = stdin {
                if let Err(err) = stdin.write_all(&html_bytes).await {
                    if err.kind() != io::ErrorKind::BrokenPipe {
                        return Err(format!("Failed writing HTML to gh stdin: {err}"));
                    }
                }
                let _ = stdin.shutdown().await;
            }
            Ok::<(), String>(())
        };
        let (write_res, output_res) = tokio::join!(write_fut, child.wait_with_output());
        let output = output_res.map_err(|e| format!("gh gist create failed: {e}"))?;
        if !output.status.success() {
            return Ok(output);
        }
        write_res?;
        Ok(output)
    })
    .await
    .map_err(|_| PublishGistError::Failed("Timed out waiting for gh gist create".to_string()))?
    .map_err(PublishGistError::Failed)?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        let detail = if stderr.is_empty() {
            format!("gh gist create exited with status {}", output.status)
        } else {
            let truncated: String = stderr.chars().take(300).collect();
            format!("gh gist create failed: {truncated}")
        };
        return Err(PublishGistError::Failed(detail));
    }

    let stdout = String::from_utf8_lossy(&output.stdout);
    let Some((gist_id, gist_url)) = parse_gist_url(&stdout) else {
        return Err(PublishGistError::Failed(
            "gh gist create did not return a valid GitHub Gist URL".to_string(),
        ));
    };

    let dir_owned = dir.to_path_buf();
    let artifact_id_owned = artifact_id.to_string();
    let gist_id_owned = gist_id.clone();
    let gist_url_owned = gist_url.clone();
    let updated = tokio::task::spawn_blocking(move || {
        update_artifact_gist_in(
            &dir_owned,
            &artifact_id_owned,
            &gist_id_owned,
            &gist_url_owned,
        )
    })
    .await
    .map_err(|e| PublishGistError::Failed(e.to_string()))?
    .map_err(|e| PublishGistError::Failed(format!("Failed saving gist metadata: {e:?}")))?;

    Ok((updated, false))
}

// ---------------------------------------------------------------------------
// `agentsterm-daemon artifact` CLI subcommand
// ---------------------------------------------------------------------------

struct CliConn {
    host: String,
    port: u16,
    token: String,
}

impl CliConn {
    fn base_url(&self) -> String {
        if self.host.contains(':') && !self.host.starts_with('[') {
            format!("http://[{}]:{}", self.host, self.port)
        } else {
            format!("http://{}:{}", self.host, self.port)
        }
    }

    fn request(
        &self,
        method: &str,
        path: &str,
        body: Option<&Value>,
    ) -> Result<Value, (i32, String)> {
        let body_bytes = body.map(|v| v.to_string().into_bytes());
        let resp = http_request(
            method,
            &self.host,
            self.port,
            path,
            Some(&self.token),
            body_bytes.as_deref(),
            Duration::from_secs(15),
        )
        .map_err(|e| {
            (
                EXIT_DAEMON,
                format!("Cannot reach daemon at {}: {e}", self.base_url()),
            )
        })?;

        if resp.status >= 200 && resp.status < 300 {
            if resp.body.is_empty() {
                return Ok(json!({}));
            }
            return resp
                .json()
                .map_err(|_| (EXIT_DAEMON, "Daemon returned non-JSON response".to_string()));
        }

        let payload = resp.json().unwrap_or_else(|_| json!({}));
        let message = payload
            .get("error")
            .and_then(Value::as_str)
            .map(str::to_string)
            .unwrap_or_else(|| format!("HTTP {} from daemon", resp.status));
        Err((EXIT_DAEMON, message))
    }
}

fn expand_tilde(raw: &str) -> PathBuf {
    if raw == "~" {
        return home_dir();
    }
    if let Some(rest) = raw.strip_prefix("~/") {
        return home_dir().join(rest);
    }
    PathBuf::from(raw)
}

/// Read-only daemon connection loader (never writes to `$AGENTSTERM_HOME`).
fn load_cli_connection(
    host_arg: Option<String>,
    port_arg: Option<u16>,
    token_arg: Option<String>,
    config_arg: Option<String>,
) -> Result<CliConn, (i32, String)> {
    let mut cfg_host: Option<String> = None;
    let mut cfg_port: Option<u16> = None;
    let mut cfg_token: Option<String> = None;

    let (path, explicit) = match config_arg {
        Some(p) => (expand_tilde(&p), true),
        None => (config_path(), false),
    };

    if explicit || path.exists() {
        let raw = fs::read_to_string(&path).map_err(|e| {
            (
                EXIT_USAGE,
                format!("Cannot read daemon config {}: {e}", path.display()),
            )
        })?;
        let parsed: Value = serde_json::from_str(&raw).map_err(|e| {
            (
                EXIT_USAGE,
                format!("Cannot read daemon config {}: {e}", path.display()),
            )
        })?;
        let obj = parsed.as_object().ok_or_else(|| {
            (
                EXIT_USAGE,
                format!(
                    "Cannot read daemon config {}: expected JSON object",
                    path.display()
                ),
            )
        })?;
        cfg_host = obj
            .get("host")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        cfg_port = obj
            .get("port")
            .and_then(Value::as_u64)
            .and_then(|p| u16::try_from(p).ok());
        cfg_token = obj.get("token").and_then(Value::as_str).map(str::to_string);
    }

    let mut host = host_arg
        .filter(|s| !s.is_empty())
        .or_else(|| env::var("AGENTS_TERM_HOST").ok().filter(|s| !s.is_empty()))
        .or_else(|| env::var("AGENTSTERM_HOST").ok().filter(|s| !s.is_empty()))
        .or(cfg_host)
        .unwrap_or_else(|| "127.0.0.1".to_string());
    if host == "0.0.0.0" || host == "::" || host == "[::]" {
        host = "127.0.0.1".to_string();
    }

    let port = if let Some(p) = port_arg {
        p
    } else if let Ok(raw) =
        env::var("AGENTS_TERM_PORT").or_else(|_| env::var("AGENT_TERMINAL_PORT"))
    {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            cfg_port.unwrap_or(7501)
        } else {
            trimmed.parse::<u16>().map_err(|_| {
                (
                    EXIT_USAGE,
                    format!("Invalid daemon port env value: {trimmed}"),
                )
            })?
        }
    } else {
        cfg_port.unwrap_or(7501)
    };

    let token = match token_arg {
        Some(t) => t,
        None => env::var("AGENTS_TERM_TOKEN").unwrap_or_else(|_| cfg_token.unwrap_or_default()),
    };

    Ok(CliConn { host, port, token })
}

fn emit_json(val: &Value, pretty: bool) {
    let mut stdout = io::stdout().lock();
    let s = if pretty {
        serde_json::to_string_pretty(val).unwrap_or_default()
    } else {
        serde_json::to_string(val).unwrap_or_default()
    };
    let _ = writeln!(stdout, "{s}");
    let _ = stdout.flush();
}

fn emit_err(msg: &str) {
    let mut stderr = io::stderr().lock();
    let _ = writeln!(stderr, "{}", json!({ "ok": false, "error": msg }));
    let _ = stderr.flush();
}

fn artifact_cli_usage(prog: &str) -> String {
    format!(
        "usage: {prog} <create|list|get> [options]\n\
\n\
Commands:\n\
  create  register an HTML artifact on the current (or --tab) tab\n\
            --file <path> | --stdin   HTML source (required)\n\
            --title <title>           optional display title (defaults to <title>)\n\
            --tab <tabId>             tab ID (defaults to $AGENTSTERM_TAB_ID)\n\
            --message <msgId>         message ID (defaults to $AGENTSTERM_MESSAGE_ID)\n\
  list    list HTML artifacts for a tab\n\
            --tab <tabId>             tab ID (defaults to $AGENTSTERM_TAB_ID)\n\
  get     fetch metadata for one artifact: {prog} get <artifactId> [--tab <tabId>]\n\
\n\
Global options:\n\
  --host <host>      daemon host (default: config.json / 127.0.0.1)\n\
  --port <port>      daemon port (default: config.json / 7501)\n\
  --token <token>    bearer token (default: config.json)\n\
  --config <path>    path to daemon config.json\n\
  --pretty           pretty-print JSON output\n"
    )
}

fn next_flag_val(args: &[String], i: &mut usize, flag: &str) -> Result<String, (i32, String)> {
    if *i + 1 >= args.len() {
        return Err((EXIT_USAGE, format!("{flag} requires a value")));
    }
    *i += 1;
    Ok(args[*i].clone())
}

pub fn run_artifact_cli(prog: &str, args: &[String]) -> i32 {
    if args.is_empty() || matches!(args[0].as_str(), "-h" | "--help" | "help") {
        print!("{}", artifact_cli_usage(prog));
        return 0;
    }

    let subcmd = args[0].as_str();
    let mut host: Option<String> = None;
    let mut port: Option<u16> = None;
    let mut token: Option<String> = None;
    let mut config: Option<String> = None;
    let mut tab_id: Option<String> = None;
    let mut message_id: Option<String> = None;
    let mut title: Option<String> = None;
    let mut file_path: Option<String> = None;
    let mut read_stdin = false;
    let mut pretty = false;
    let mut positionals: Vec<String> = Vec::new();

    let mut i = 1;
    while i < args.len() {
        let arg = args[i].as_str();
        let res: Result<(), (i32, String)> = (|| {
            if arg == "-h" || arg == "--help" {
                print!("{}", artifact_cli_usage(prog));
                std::process::exit(0);
            } else if arg == "--pretty" {
                pretty = true;
            } else if arg == "--stdin" {
                read_stdin = true;
            } else if arg == "--host" {
                host = Some(next_flag_val(args, &mut i, "--host")?);
            } else if let Some(v) = arg.strip_prefix("--host=") {
                host = Some(v.to_string());
            } else if arg == "--port" {
                let raw = next_flag_val(args, &mut i, "--port")?;
                port = Some(
                    raw.parse::<u16>()
                        .map_err(|_| (EXIT_USAGE, format!("Invalid --port: {raw}")))?,
                );
            } else if let Some(v) = arg.strip_prefix("--port=") {
                port = Some(
                    v.parse::<u16>()
                        .map_err(|_| (EXIT_USAGE, format!("Invalid --port: {v}")))?,
                );
            } else if arg == "--token" {
                token = Some(next_flag_val(args, &mut i, "--token")?);
            } else if let Some(v) = arg.strip_prefix("--token=") {
                token = Some(v.to_string());
            } else if arg == "--config" {
                config = Some(next_flag_val(args, &mut i, "--config")?);
            } else if let Some(v) = arg.strip_prefix("--config=") {
                config = Some(v.to_string());
            } else if arg == "--tab" {
                tab_id = Some(next_flag_val(args, &mut i, "--tab")?);
            } else if let Some(v) = arg.strip_prefix("--tab=") {
                tab_id = Some(v.to_string());
            } else if arg == "--message" {
                message_id = Some(next_flag_val(args, &mut i, "--message")?);
            } else if let Some(v) = arg.strip_prefix("--message=") {
                message_id = Some(v.to_string());
            } else if arg == "--title" {
                title = Some(next_flag_val(args, &mut i, "--title")?);
            } else if let Some(v) = arg.strip_prefix("--title=") {
                title = Some(v.to_string());
            } else if arg == "--file" || arg == "-f" {
                file_path = Some(next_flag_val(args, &mut i, arg)?);
            } else if let Some(v) = arg.strip_prefix("--file=") {
                file_path = Some(v.to_string());
            } else if arg.starts_with('-') {
                return Err((EXIT_USAGE, format!("Unknown option: {arg}")));
            } else {
                positionals.push(arg.to_string());
            }
            Ok(())
        })();
        if let Err((code, msg)) = res {
            emit_err(&msg);
            return code;
        }
        i += 1;
    }

    let resolved_tab = tab_id
        .or_else(|| env::var("AGENTSTERM_TAB_ID").ok())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let Some(tab_id) = resolved_tab else {
        emit_err("Missing tab ID: pass --tab <tabId> or run inside an AgentsTerm tab with $AGENTSTERM_TAB_ID set");
        return EXIT_USAGE;
    };

    let conn = match load_cli_connection(host, port, token, config) {
        Ok(c) => c,
        Err((code, msg)) => {
            emit_err(&msg);
            return code;
        }
    };

    let encoded_tab = urlencoding::encode(&tab_id);
    match subcmd {
        "create" => {
            if file_path.is_some() && read_stdin {
                emit_err("Specify either --file <path> or --stdin, not both");
                return EXIT_USAGE;
            }
            let html = if let Some(path) = file_path {
                match fs::read_to_string(expand_tilde(&path)) {
                    Ok(content) => content,
                    Err(e) => {
                        emit_err(&format!("Failed to read {path}: {e}"));
                        return EXIT_USAGE;
                    }
                }
            } else if read_stdin {
                let mut buf = String::new();
                if let Err(e) = io::stdin().read_to_string(&mut buf) {
                    emit_err(&format!("Failed to read HTML from stdin: {e}"));
                    return EXIT_USAGE;
                }
                buf
            } else {
                emit_err("Provide HTML input via --file <path> or --stdin");
                return EXIT_USAGE;
            };

            let resolved_msg = message_id
                .or_else(|| env::var("AGENTSTERM_MESSAGE_ID").ok())
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());

            let mut body = json!({ "html": html });
            if let Some(t) = title.filter(|s| !s.trim().is_empty()) {
                body["title"] = json!(t);
            }
            if let Some(m) = resolved_msg {
                body["messageId"] = json!(m);
            }

            let path = format!("/api/tabs/{encoded_tab}/artifacts");
            match conn.request("POST", &path, Some(&body)) {
                Ok(mut resp) => {
                    if let Some(obj) = resp.as_object_mut() {
                        obj.insert("ok".into(), json!(true));
                    }
                    emit_json(&resp, pretty);
                    0
                }
                Err((code, msg)) => {
                    emit_err(&msg);
                    code
                }
            }
        }
        "list" => {
            let path = format!("/api/tabs/{encoded_tab}/artifacts");
            match conn.request("GET", &path, None) {
                Ok(mut resp) => {
                    if let Some(obj) = resp.as_object_mut() {
                        obj.insert("ok".into(), json!(true));
                    }
                    emit_json(&resp, pretty);
                    0
                }
                Err((code, msg)) => {
                    emit_err(&msg);
                    code
                }
            }
        }
        "get" => {
            let Some(artifact_id) = positionals
                .first()
                .map(|s| s.trim())
                .filter(|s| !s.is_empty())
            else {
                emit_err("Usage: get <artifactId> [--tab <tabId>]");
                return EXIT_USAGE;
            };
            let encoded_id = urlencoding::encode(artifact_id);
            let path = format!("/api/tabs/{encoded_tab}/artifacts/{encoded_id}");
            match conn.request("GET", &path, None) {
                Ok(mut resp) => {
                    if let Some(obj) = resp.as_object_mut() {
                        obj.insert("ok".into(), json!(true));
                    }
                    emit_json(&resp, pretty);
                    0
                }
                Err((code, msg)) => {
                    emit_err(&msg);
                    code
                }
            }
        }
        other => {
            emit_err(&format!(
                "Unknown artifact subcommand: {other}. Expected create, list, or get."
            ));
            EXIT_USAGE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("agentsterm-art-{tag}-{}", rand_hex(6)));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn artifact_ids_reject_traversal() {
        assert!(is_safe_artifact_id("art_0123456789abcdef"));
        assert!(is_safe_artifact_id("art_ABCDEF0123"));
        assert!(!is_safe_artifact_id("art_"));
        assert!(!is_safe_artifact_id("att_0123456789abcdef"));
        assert!(!is_safe_artifact_id("art_../../etc/passwd"));
        assert!(!is_safe_artifact_id("../art_00"));
        assert!(!is_safe_artifact_id("art_00.html"));
        assert!(!is_safe_artifact_id(&format!("art_{}", "a".repeat(65))));
    }

    #[test]
    fn gist_id_validation_matches_viewer_contract() {
        assert!(is_valid_gist_id("0123456789"));
        assert!(is_valid_gist_id("a1b2c3d4e5f60718293a4b5c6d7e8f90"));
        assert!(!is_valid_gist_id("012345678"));
        assert!(!is_valid_gist_id("not-hex-characters!!"));
        assert!(!is_valid_gist_id(&"a".repeat(65)));
    }

    #[test]
    fn extracts_and_normalizes_html_title() {
        assert_eq!(
            extract_html_title("<!doctype html><html><head><TITLE>  Sales &amp; Growth\n Chart </TITLE></head></html>"),
            Some("Sales & Growth Chart".to_string())
        );
        assert_eq!(
            resolve_artifact_title(Some("  Explicit Title  "), "<title>Ignored</title>"),
            "Explicit Title"
        );
        assert_eq!(
            resolve_artifact_title(Some("   "), "<title>From Tag</title>"),
            "From Tag"
        );
        assert_eq!(
            resolve_artifact_title(None, "<h1>No title tag</h1>"),
            "HTML Artifact"
        );
    }

    #[test]
    fn generates_safe_filenames() {
        assert_eq!(
            artifact_filename("Q4 Revenue / Profit & Loss!", "art_deadbeef"),
            "q4-revenue-profit-loss.html"
        );
        assert_eq!(
            artifact_filename("   !!!  ", "art_deadbeef"),
            "art_deadbeef.html"
        );
    }

    #[test]
    fn parses_gist_urls_from_gh_stdout() {
        let (id, url) =
            parse_gist_url("https://gist.github.com/octocat/a1b2c3d4e5f60718293a4b5c6d7e8f90\n")
                .expect("should parse user/id url");
        assert_eq!(id, "a1b2c3d4e5f60718293a4b5c6d7e8f90");
        assert_eq!(
            url,
            "https://gist.github.com/octocat/a1b2c3d4e5f60718293a4b5c6d7e8f90"
        );

        let (id2, url2) =
            parse_gist_url("Created gist: https://gist.github.com/0123456789abcdef/\n")
                .expect("should parse direct gist url");
        assert_eq!(id2, "0123456789abcdef");
        assert_eq!(url2, "https://gist.github.com/0123456789abcdef");

        assert!(parse_gist_url("https://example.com/0123456789abcdef").is_none());
        assert!(parse_gist_url("https://gist.github.com/octocat/short").is_none());
    }

    #[test]
    fn create_list_get_read_and_update_gist_roundtrip() {
        let dir = temp_dir("roundtrip");
        let html = "<!DOCTYPE html><html><head><title>Demo App</title></head><body><h1>Hi</h1></body></html>";
        let created = create_artifact_in(&dir, "tab_abc123", html, None, Some("msg_1")).unwrap();
        let id = created["id"].as_str().unwrap();
        assert!(is_safe_artifact_id(id));
        assert_eq!(created["tabId"], "tab_abc123");
        assert_eq!(created["messageId"], "msg_1");
        assert_eq!(created["title"], "Demo App");
        assert_eq!(created["mimeType"], "text/html");
        assert_eq!(created["bytes"], html.len() as u64);
        assert_eq!(created["sha256"], sha256_hex(html.as_bytes()));
        assert!(created["gistId"].is_null());
        assert!(created["gistUrl"].is_null());

        let listed = list_artifacts_in(&dir);
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0]["id"], id);

        let (meta, content) = read_artifact_content_in(&dir, id).unwrap();
        assert_eq!(meta["id"], id);
        assert_eq!(content, html.as_bytes());

        let updated = update_artifact_gist_in(
            &dir,
            id,
            "a1b2c3d4e5f60718",
            "https://gist.github.com/user/a1b2c3d4e5f60718",
        )
        .unwrap();
        assert_eq!(updated["gistId"], "a1b2c3d4e5f60718");
        assert_eq!(
            updated["gistUrl"],
            "https://gist.github.com/user/a1b2c3d4e5f60718"
        );

        let reloaded = get_artifact_in(&dir, id).unwrap();
        assert_eq!(reloaded["gistId"], "a1b2c3d4e5f60718");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rejects_empty_oversized_and_over_limit_artifacts() {
        let dir = temp_dir("limits");
        assert_eq!(
            create_artifact_in(&dir, "tab_1", "   \n ", None, None),
            Err(ArtifactError::Empty)
        );
        let huge = "a".repeat(MAX_ARTIFACT_BYTES + 1);
        assert_eq!(
            create_artifact_in(&dir, "tab_1", &huge, None, None),
            Err(ArtifactError::TooLarge)
        );
        for i in 0..MAX_ARTIFACTS_PER_TAB {
            create_artifact_in(&dir, "tab_1", &format!("<h1>{i}</h1>"), None, None).unwrap();
        }
        assert_eq!(
            create_artifact_in(&dir, "tab_1", "<h1>overflow</h1>", None, None),
            Err(ArtifactError::LimitReached)
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn publish_gist_handles_missing_gh_and_not_found() {
        let dir = temp_dir("gist-unit");
        let missing = publish_artifact_to_gist_in(&dir, "art_0000000000000000", false, None).await;
        assert_eq!(missing, Err(PublishGistError::NotFound));

        let created = create_artifact_in(&dir, "tab_1", "<h1>Hello</h1>", None, None).unwrap();
        let id = created["id"].as_str().unwrap();
        let no_gh = publish_artifact_to_gist_in(&dir, id, false, None).await;
        assert_eq!(no_gh, Err(PublishGistError::GhNotInstalled));
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn publish_gist_surfaces_stderr_on_early_exit_times_out_on_hang_and_hardens_flags() {
        use std::os::unix::fs::PermissionsExt;

        let dir = temp_dir("gist-hardening");
        let large_html = format!("<h1>{}</h1>", "A".repeat(256 * 1024));
        let created = create_artifact_in(
            &dir,
            "tab_1",
            &large_html,
            Some("--public dash title"),
            None,
        )
        .unwrap();
        let id = created["id"].as_str().unwrap();

        // 1) Early exit before draining >64 KB stdin must report gh's real stderr, not BrokenPipe.
        let early_exit_gh = dir.join("gh-early-exit");
        fs::write(
            &early_exit_gh,
            "#!/usr/bin/env sh\n\
             if [ \"$1\" = \"auth\" ]; then echo tok; exit 0; fi\n\
             echo \"HTTP 403: gist scope missing\" >&2\n\
             exit 1\n",
        )
        .unwrap();
        fs::set_permissions(&early_exit_gh, fs::Permissions::from_mode(0o755)).unwrap();
        let err = publish_artifact_to_gist_in(&dir, id, false, early_exit_gh.to_str())
            .await
            .expect_err("expected failure");
        match err {
            PublishGistError::Failed(msg) => {
                assert!(msg.contains("gist scope missing"), "unexpected msg: {msg}");
            }
            other => panic!("unexpected error: {other:?}"),
        }

        // 2) Hung gh that never drains >64 KB stdin must hit publish_timeout instead of hanging.
        let hang_gh = dir.join("gh-hang");
        fs::write(
            &hang_gh,
            "#!/usr/bin/env sh\n\
             if [ \"$1\" = \"auth\" ]; then echo tok; exit 0; fi\n\
             sleep 30\n",
        )
        .unwrap();
        fs::set_permissions(&hang_gh, fs::Permissions::from_mode(0o755)).unwrap();
        let err = publish_artifact_to_gist_with_timeout(
            &dir,
            id,
            false,
            hang_gh.to_str(),
            Duration::from_millis(200),
        )
        .await
        .expect_err("expected timeout");
        match err {
            PublishGistError::Failed(msg) => {
                assert!(msg.contains("Timed out"), "unexpected msg: {msg}");
            }
            other => panic!("unexpected error: {other:?}"),
        }

        // 3) Flags use --desc=... / --filename=... and GH_PROMPT_DISABLED=1 is set.
        let args_out = dir.join("args.txt");
        let inspect_gh = dir.join("gh-inspect");
        fs::write(
            &inspect_gh,
            format!(
                "#!/usr/bin/env sh\n\
                 if [ \"$1\" = \"auth\" ]; then\n\
                   [ \"${{GH_PROMPT_DISABLED:-}}\" = \"1\" ] || exit 9\n\
                   echo tok; exit 0;\n\
                 fi\n\
                 [ \"${{GH_PROMPT_DISABLED:-}}\" = \"1\" ] || exit 8\n\
                 printf '%s\\n' \"$@\" > \"{}\"\n\
                 cat > /dev/null\n\
                 echo 'https://gist.github.com/octocat/0123456789abcdef0123'\n",
                args_out.display()
            ),
        )
        .unwrap();
        fs::set_permissions(&inspect_gh, fs::Permissions::from_mode(0o755)).unwrap();
        let (updated, already) = publish_artifact_to_gist_in(&dir, id, false, inspect_gh.to_str())
            .await
            .expect("should publish");
        assert!(!already);
        assert_eq!(updated["gistId"], "0123456789abcdef0123");
        let recorded: Vec<String> = fs::read_to_string(&args_out)
            .unwrap()
            .lines()
            .map(str::to_string)
            .collect();
        assert_eq!(
            recorded,
            vec![
                "gist",
                "create",
                "--desc=--public dash title",
                "--filename=public-dash-title.html",
                "-",
            ]
        );

        let _ = fs::remove_dir_all(&dir);
    }
}
