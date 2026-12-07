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

use crate::protocol::HtmlArtifact;
use crate::sys::config::{
    config_path, enriched_path, ensure_dir_0700, home_dir, resolve_binary, tab_artifacts_dir,
    write_atomic_file,
};
use crate::sys::http_client::http_request;
use crate::sys::util::{now_ms, percent_encode, rand_hex};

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
/// Limit for the `gh auth token` probe behind `/api/info` and the WebSocket snapshot. A credential
/// lookup can hang (for example on a keyring that never answers), and both wait for this probe.
const GH_AUTH_PROBE_TIMEOUT: Duration = Duration::from_secs(3);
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

/// Stores a new HTML artifact in `dir` and returns its persisted metadata.
fn create_artifact_in(
    dir: &Path,
    tab_id: &str,
    html: &str,
    title: Option<&str>,
    message_id: Option<&str>,
) -> Result<HtmlArtifact, ArtifactError> {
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
    let meta = HtmlArtifact {
        id,
        tab_id: tab_id.to_string(),
        message_id: clean_msg_id,
        title: resolved_title,
        mime_type: ARTIFACT_MIME_TYPE.to_string(),
        bytes: bytes.len() as u64,
        sha256: Some(sha256_hex(bytes)),
        created_at: now_ms(),
        updated_at: None,
        gist_id: None,
        gist_url: None,
    };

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
fn create_artifact(
    tab_id: &str,
    html: &str,
    title: Option<&str>,
    message_id: Option<&str>,
) -> Result<HtmlArtifact, ArtifactError> {
    let dir = tab_artifacts_dir(tab_id).ok_or(ArtifactError::InvalidTab)?;
    create_artifact_in(&dir, tab_id, html, title, message_id)
}

/// Async facade for [`create_artifact`] that runs filesystem I/O on Tokio's blocking pool.
pub async fn create_artifact_async(
    tab_id: String,
    html: String,
    title: Option<String>,
    message_id: Option<String>,
) -> Result<HtmlArtifact, ArtifactError> {
    tokio::task::spawn_blocking(move || {
        create_artifact(&tab_id, &html, title.as_deref(), message_id.as_deref())
    })
    .await
    .unwrap_or_else(|e| Err(ArtifactError::Io(e.to_string())))
}

/// Loads metadata for a single artifact in `dir`, verifying its backing `.html` file exists.
fn get_artifact_in(dir: &Path, artifact_id: &str) -> Option<HtmlArtifact> {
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
    let val: HtmlArtifact = serde_json::from_str(&raw).ok()?;
    if val.id != artifact_id {
        return None;
    }
    Some(val)
}

fn get_artifact(tab_id: &str, artifact_id: &str) -> Option<HtmlArtifact> {
    let dir = tab_artifacts_dir(tab_id)?;
    get_artifact_in(&dir, artifact_id)
}

/// Async facade for [`get_artifact`] that runs filesystem I/O on Tokio's blocking pool.
pub async fn get_artifact_async(tab_id: String, artifact_id: String) -> Option<HtmlArtifact> {
    tokio::task::spawn_blocking(move || get_artifact(&tab_id, &artifact_id))
        .await
        .ok()
        .flatten()
}

/// Lists all valid artifacts in `dir`, ordered oldest-to-newest by `(createdAt, id)`.
fn list_artifacts_in(dir: &Path) -> Vec<HtmlArtifact> {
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
        a.created_at
            .cmp(&b.created_at)
            .then_with(|| a.id.cmp(&b.id))
    });
    items
}

fn list_artifacts(tab_id: &str) -> Vec<HtmlArtifact> {
    let Some(dir) = tab_artifacts_dir(tab_id) else {
        return Vec::new();
    };
    list_artifacts_in(&dir)
}

/// Async facade for [`list_artifacts`] that runs directory scanning on Tokio's blocking pool.
pub async fn list_artifacts_async(tab_id: String) -> Vec<HtmlArtifact> {
    tokio::task::spawn_blocking(move || {
        let _span = crate::sys::trace::span("artifacts.list");
        list_artifacts(&tab_id)
    })
    .await
    .unwrap_or_default()
}

/// Loads metadata and raw UTF-8 HTML bytes for an artifact in `dir`.
fn read_artifact_content_in(dir: &Path, artifact_id: &str) -> Option<(HtmlArtifact, Vec<u8>)> {
    let meta = get_artifact_in(dir, artifact_id)?;
    let (html_path, _) = artifact_paths(dir, artifact_id);
    let bytes = fs::read(&html_path).ok()?;
    Some((meta, bytes))
}

fn read_artifact_content(tab_id: &str, artifact_id: &str) -> Option<(HtmlArtifact, Vec<u8>)> {
    let dir = tab_artifacts_dir(tab_id)?;
    read_artifact_content_in(&dir, artifact_id)
}

/// Async facade for [`read_artifact_content`] that runs filesystem I/O on Tokio's blocking pool.
pub async fn read_artifact_content_async(
    tab_id: String,
    artifact_id: String,
) -> Option<(HtmlArtifact, Vec<u8>)> {
    tokio::task::spawn_blocking(move || read_artifact_content(&tab_id, &artifact_id))
        .await
        .ok()
        .flatten()
}

/// Replaces the HTML of an existing artifact in `dir`, keeping its ID, owning message and
/// creation time. A blank `title` keeps the current title. The published Gist link is cleared
/// because it would otherwise keep pointing at the previous content.
fn update_artifact_in(
    dir: &Path,
    artifact_id: &str,
    html: &str,
    title: Option<&str>,
) -> Result<HtmlArtifact, ArtifactError> {
    if html.trim().is_empty() {
        return Err(ArtifactError::Empty);
    }
    if html.len() > MAX_ARTIFACT_BYTES {
        return Err(ArtifactError::TooLarge);
    }
    let mut meta = get_artifact_in(dir, artifact_id).ok_or(ArtifactError::NotFound)?;
    let bytes = html.as_bytes();
    if let Some(explicit) = title.and_then(normalize_title) {
        meta.title = explicit;
    }
    meta.bytes = bytes.len() as u64;
    meta.sha256 = Some(sha256_hex(bytes));
    meta.updated_at = Some(now_ms());
    meta.gist_id = None;
    meta.gist_url = None;

    let (html_path, meta_path) = artifact_paths(dir, artifact_id);
    let mut meta_bytes =
        serde_json::to_vec_pretty(&meta).map_err(|e| ArtifactError::Io(e.to_string()))?;
    meta_bytes.push(b'\n');
    write_atomic_file(&html_path, bytes, 0o600).map_err(|e| ArtifactError::Io(e.to_string()))?;
    write_atomic_file(&meta_path, &meta_bytes, 0o600)
        .map_err(|e| ArtifactError::Io(e.to_string()))?;
    Ok(meta)
}

/// Replaces the HTML of an artifact under `$AGENTSTERM_HOME/agents_tabs/<tabId>/artifacts/`.
fn update_artifact(
    tab_id: &str,
    artifact_id: &str,
    html: &str,
    title: Option<&str>,
) -> Result<HtmlArtifact, ArtifactError> {
    let dir = tab_artifacts_dir(tab_id).ok_or(ArtifactError::InvalidTab)?;
    update_artifact_in(&dir, artifact_id, html, title)
}

/// Async facade for [`update_artifact`] that runs filesystem I/O on Tokio's blocking pool.
pub async fn update_artifact_async(
    tab_id: String,
    artifact_id: String,
    html: String,
    title: Option<String>,
) -> Result<HtmlArtifact, ArtifactError> {
    tokio::task::spawn_blocking(move || {
        update_artifact(&tab_id, &artifact_id, &html, title.as_deref())
    })
    .await
    .unwrap_or_else(|e| Err(ArtifactError::Io(e.to_string())))
}

/// Atomically updates an artifact's persisted `gistId` and `gistUrl`.
fn update_artifact_gist_in(
    dir: &Path,
    artifact_id: &str,
    gist_id: &str,
    gist_url: &str,
) -> Result<HtmlArtifact, ArtifactError> {
    let mut meta = get_artifact_in(dir, artifact_id).ok_or(ArtifactError::NotFound)?;
    meta.gist_id = Some(gist_id.to_string());
    meta.gist_url = Some(gist_url.to_string());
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
    search_path: String,
    available: bool,
}

fn gh_auth_cache() -> &'static Mutex<GhAuthCache> {
    static CACHE: OnceLock<Mutex<GhAuthCache>> = OnceLock::new();
    CACHE.get_or_init(|| {
        Mutex::new(GhAuthCache {
            at: None,
            search_path: String::new(),
            available: false,
        })
    })
}

fn check_gh_authenticated_uncached() -> bool {
    let Some(gh_bin) = resolve_binary("gh") else {
        return false;
    };
    gh_prints_token_within(&gh_bin, GH_AUTH_PROBE_TIMEOUT)
}

/// Runs `gh auth token` and reports whether it printed a token, giving up after `timeout`.
/// The token is only checked for being non-empty; it is never kept.
fn gh_prints_token_within(gh_bin: &str, timeout: Duration) -> bool {
    let deadline = Instant::now() + timeout;
    let spawned = Command::new(gh_bin)
        .args(["auth", "token"])
        .env("PATH", enriched_path())
        .env("GH_PROMPT_DISABLED", "1")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn();
    let Ok(mut child) = spawned else {
        return false;
    };
    // Read on a separate thread: a helper process that outlives `gh` can keep the pipe open, and
    // the read must not outlast the deadline either.
    let (printed_tx, printed_rx) = std::sync::mpsc::channel();
    if let Some(mut stdout) = child.stdout.take() {
        std::thread::spawn(move || {
            let mut bytes = Vec::new();
            let _ = stdout.read_to_end(&mut bytes);
            let _ = printed_tx.send(bytes.iter().any(|b| !b.is_ascii_whitespace()));
        });
    }
    let mut poll_delay = Duration::from_millis(1);
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let left = deadline.saturating_duration_since(Instant::now());
                return status.success() && printed_rx.recv_timeout(left).unwrap_or(false);
            }
            Ok(None) if Instant::now() < deadline => {
                std::thread::sleep(poll_delay);
                poll_delay = (poll_delay * 2).min(Duration::from_millis(10));
            }
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                return false;
            }
        }
    }
}

/// Reports whether `gh` is installed and authenticated on the VM (cached for 30 seconds).
/// Never stores or logs the returned token.
pub fn gist_publish_available(use_cache: bool) -> bool {
    let search_path = enriched_path();
    if use_cache {
        if let Ok(guard) = gh_auth_cache().lock() {
            if let Some(at) = guard.at {
                if at.elapsed() < GH_AUTH_CACHE_TTL && guard.search_path == search_path {
                    return guard.available;
                }
            }
        }
    }
    let available = check_gh_authenticated_uncached();
    if let Ok(mut guard) = gh_auth_cache().lock() {
        guard.at = Some(Instant::now());
        guard.search_path = search_path;
        guard.available = available;
    }
    available
}

/// Publishes an artifact's HTML as a Secret Gist via `gh gist create` (never `--public`).
///
/// Returns `(metadata, already_published)`. If the artifact already has a `gistId`/`gistUrl`
/// and `force` is false, returns the existing metadata without calling `gh`.
pub async fn publish_artifact_to_gist_async(
    tab_id: String,
    artifact_id: String,
    force: bool,
) -> Result<(HtmlArtifact, bool), PublishGistError> {
    let Some(dir) = tab_artifacts_dir(&tab_id) else {
        return Err(PublishGistError::NotFound);
    };
    let gh_bin = tokio::task::spawn_blocking(|| resolve_binary("gh"))
        .await
        .ok()
        .flatten();
    publish_artifact_to_gist_in(&dir, &artifact_id, force, gh_bin.as_deref()).await
}

async fn publish_artifact_to_gist_in(
    dir: &Path,
    artifact_id: &str,
    force: bool,
    gh_bin: Option<&str>,
) -> Result<(HtmlArtifact, bool), PublishGistError> {
    publish_artifact_to_gist_with_timeout(dir, artifact_id, force, gh_bin, GH_PUBLISH_TIMEOUT).await
}

async fn publish_artifact_to_gist_with_timeout(
    dir: &Path,
    artifact_id: &str,
    force: bool,
    gh_bin: Option<&str>,
    publish_timeout: Duration,
) -> Result<(HtmlArtifact, bool), PublishGistError> {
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
        let existing_id = meta.gist_id.as_deref().unwrap_or("");
        let existing_url = meta.gist_url.as_deref().unwrap_or("");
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
    if let Ok(mut guard) = gh_auth_cache().lock() {
        guard.at = Some(Instant::now());
        guard.search_path = enriched_path();
        guard.available = is_authed;
    }
    if !is_authed {
        return Err(PublishGistError::GhNotAuthenticated);
    }

    let title = if meta.title.is_empty() {
        DEFAULT_ARTIFACT_TITLE.to_string()
    } else {
        meta.title.clone()
    };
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
        "usage: {prog} <create|update|preview|list|get> [options]\n\
\n\
Commands:\n\
  create  register an HTML artifact on the current (or --tab) tab\n\
            --file <path> | --stdin   HTML source (required)\n\
            --title <title>           optional display title (defaults to <title>)\n\
            --tab <tabId>             tab ID (defaults to $AGENTSTERM_TAB_ID)\n\
            --message <msgId>         message ID (defaults to $AGENTSTERM_MESSAGE_ID)\n\
  update  replace the HTML of an existing artifact, keeping its ID and card:\n\
          {prog} update <artifactId> (--file <path> | --stdin) [--title <title>]\n\
            Use this to fix or revise an artifact instead of creating another one.\n\
  preview render HTML in the phone's own WebView, off screen, and save a PNG of it:\n\
          {prog} preview (--file <path> | --stdin | <artifactId>) [-o <png>] [--wait-ms <n>]\n\
            Look at the PNG before `create` or `update`: it shows what the user will see.\n\
            Prints the PNG path, the viewport the page saw and its console errors.\n\
            Exit code 3 means no phone can render it right now (app not connected, too old,\n\
            or Settings > Debug sharing > Allow VM agents to inspect the app is off).\n\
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

/// Reads the HTML source for `create` / `update` from `--file <path>` or `--stdin`.
fn read_cli_html(file_path: Option<&str>, read_stdin: bool) -> Result<String, String> {
    match (file_path, read_stdin) {
        (Some(_), true) => Err("Specify either --file <path> or --stdin, not both".to_string()),
        (Some(path), false) => fs::read_to_string(expand_tilde(path))
            .map_err(|e| format!("Failed to read {path}: {e}")),
        (None, true) => {
            let mut buf = String::new();
            io::stdin()
                .read_to_string(&mut buf)
                .map_err(|e| format!("Failed to read HTML from stdin: {e}"))?;
            Ok(buf)
        }
        (None, false) => Err("Provide HTML input via --file <path> or --stdin".to_string()),
    }
}

pub fn run_artifact_cli(prog: &str, args: &[String]) -> i32 {
    if args.is_empty() || matches!(args[0].as_str(), "-h" | "--help" | "help") {
        print!("{}", artifact_cli_usage(prog));
        return 0;
    }

    let subcmd = args[0].as_str();
    if subcmd == "preview" {
        // Previews are rendered by the phone app, so they go through the app command channel.
        let mut forwarded = vec!["artifact-preview".to_string()];
        forwarded.extend_from_slice(&args[1..]);
        return crate::cli::app::run_app_cli(prog, &forwarded);
    }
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

    let encoded_tab = percent_encode(&tab_id);
    match subcmd {
        "create" => {
            let html = match read_cli_html(file_path.as_deref(), read_stdin) {
                Ok(html) => html,
                Err(msg) => {
                    emit_err(&msg);
                    return EXIT_USAGE;
                }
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
        "update" => {
            let Some(artifact_id) = positionals
                .first()
                .map(|s| s.trim())
                .filter(|s| !s.is_empty())
            else {
                emit_err("Usage: update <artifactId> (--file <path> | --stdin) [--title <title>]");
                return EXIT_USAGE;
            };
            let html = match read_cli_html(file_path.as_deref(), read_stdin) {
                Ok(html) => html,
                Err(msg) => {
                    emit_err(&msg);
                    return EXIT_USAGE;
                }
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

            let encoded_id = percent_encode(artifact_id);
            let path = format!("/api/tabs/{encoded_tab}/artifacts/{encoded_id}");
            match conn.request("PUT", &path, Some(&body)) {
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
            let encoded_id = percent_encode(artifact_id);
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
                "Unknown artifact subcommand: {other}. Expected create, update, preview, list, or get."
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
    fn update_replaces_html_and_clears_gist_but_keeps_identity() {
        let dir = temp_dir("update");
        let created =
            create_artifact_in(&dir, "tab_1", "<h1>one</h1>", Some("Deck"), Some("msg_1")).unwrap();
        update_artifact_gist_in(
            &dir,
            &created.id,
            "abc123",
            "https://gist.github.com/u/abc123",
        )
        .unwrap();

        let updated = update_artifact_in(&dir, &created.id, "<h1>two!</h1>", Some("  ")).unwrap();
        assert_eq!(updated.id, created.id);
        assert_eq!(updated.title, "Deck");
        assert_eq!(updated.message_id.as_deref(), Some("msg_1"));
        assert_eq!(updated.created_at, created.created_at);
        assert_eq!(updated.bytes, "<h1>two!</h1>".len() as u64);
        assert_eq!(updated.sha256, Some(sha256_hex(b"<h1>two!</h1>")));
        assert!(updated.updated_at.is_some());
        assert_eq!(updated.gist_id, None);
        assert_eq!(updated.gist_url, None);

        let (meta, bytes) = read_artifact_content_in(&dir, &created.id).unwrap();
        assert_eq!(meta, updated);
        assert_eq!(bytes, b"<h1>two!</h1>");
        assert_eq!(list_artifacts_in(&dir).len(), 1);

        let retitled = update_artifact_in(&dir, &created.id, "<p>3</p>", Some("New")).unwrap();
        assert_eq!(retitled.title, "New");

        assert_eq!(
            update_artifact_in(&dir, &created.id, "  ", None),
            Err(ArtifactError::Empty)
        );
        assert_eq!(
            update_artifact_in(&dir, &created.id, &"x".repeat(MAX_ARTIFACT_BYTES + 1), None),
            Err(ArtifactError::TooLarge)
        );
        assert_eq!(
            update_artifact_in(&dir, "art_ffffffffffffffff", "<p>x</p>", None),
            Err(ArtifactError::NotFound)
        );
        // Rejected updates leave the stored version alone.
        assert_eq!(
            read_artifact_content_in(&dir, &created.id).unwrap().1,
            b"<p>3</p>"
        );
        let _ = fs::remove_dir_all(&dir);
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
        let id = created.id.as_str();
        assert!(is_safe_artifact_id(id));
        assert_eq!(created.tab_id, "tab_abc123");
        assert_eq!(created.message_id.as_deref(), Some("msg_1"));
        assert_eq!(created.title, "Demo App");
        assert_eq!(created.mime_type, "text/html");
        assert_eq!(created.bytes, html.len() as u64);
        assert_eq!(
            created.sha256.as_deref(),
            Some(sha256_hex(html.as_bytes()).as_str())
        );
        assert_eq!(created.gist_id, None);
        assert_eq!(created.gist_url, None);

        let listed = list_artifacts_in(&dir);
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].id, id);

        let (meta, content) = read_artifact_content_in(&dir, id).unwrap();
        assert_eq!(meta.id, id);
        assert_eq!(content, html.as_bytes());

        let updated = update_artifact_gist_in(
            &dir,
            id,
            "a1b2c3d4e5f60718",
            "https://gist.github.com/user/a1b2c3d4e5f60718",
        )
        .unwrap();
        assert_eq!(updated.gist_id.as_deref(), Some("a1b2c3d4e5f60718"));
        assert_eq!(
            updated.gist_url.as_deref(),
            Some("https://gist.github.com/user/a1b2c3d4e5f60718")
        );

        let reloaded = get_artifact_in(&dir, id).unwrap();
        assert_eq!(reloaded.gist_id.as_deref(), Some("a1b2c3d4e5f60718"));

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

    #[test]
    fn gh_token_probe_reads_the_answer_and_gives_up_on_a_hung_lookup() {
        use std::os::unix::fs::PermissionsExt;

        let dir = temp_dir("gh-probe");
        fs::create_dir_all(&dir).unwrap();
        let script = |name: &str, body: &str| {
            let path = dir.join(name);
            fs::write(&path, format!("#!/bin/sh\n{body}\n")).unwrap();
            fs::set_permissions(&path, fs::Permissions::from_mode(0o755)).unwrap();
            path.to_string_lossy().to_string()
        };
        let long = Duration::from_secs(30);

        assert!(gh_prints_token_within(
            &script("gh-authed", "printf 'fake-test-token\\n'"),
            long
        ));
        assert!(!gh_prints_token_within(
            &script("gh-unauthed", "exit 1"),
            long
        ));
        assert!(!gh_prints_token_within(
            &script("gh-empty", "printf '\\n'"),
            long
        ));
        assert!(!gh_prints_token_within(
            &dir.join("gh-missing").to_string_lossy(),
            long
        ));

        // A lookup that never answers, and one whose helper keeps the output pipe open after
        // `gh` itself has exited: both must return at the deadline.
        for (name, body) in [
            ("gh-hung", "exec sleep 30"),
            ("gh-open-pipe", "sleep 5 &\nexit 0"),
        ] {
            let started = Instant::now();
            assert!(!gh_prints_token_within(
                &script(name, body),
                Duration::from_millis(300)
            ));
            assert!(
                started.elapsed() < Duration::from_secs(10),
                "{name} was not bounded"
            );
        }
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn publish_gist_handles_missing_gh_and_not_found() {
        let dir = temp_dir("gist-unit");
        let missing = publish_artifact_to_gist_in(&dir, "art_0000000000000000", false, None).await;
        assert_eq!(missing, Err(PublishGistError::NotFound));

        let created = create_artifact_in(&dir, "tab_1", "<h1>Hello</h1>", None, None).unwrap();
        let id = created.id.as_str();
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
        let id = created.id.as_str();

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
        assert_eq!(updated.gist_id.as_deref(), Some("0123456789abcdef0123"));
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
