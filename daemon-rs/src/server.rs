use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{DefaultBodyLimit, MatchedPath, Path as AxumPath, Query, Request, State};
use axum::http::{HeaderMap, StatusCode};
use axum::middleware::Next;
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post};
use axum::{Json, Router};
use base64::Engine;
use chrono::{TimeZone, Utc};
use futures_util::{SinkExt, StreamExt};
use regex::Regex;
use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::net::SocketAddr;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::net::TcpListener;
use tokio::sync::{mpsc, Notify};

use crate::app_state::{AppStateBroker, DEFAULT_COMMAND_TIMEOUT_MS};
use crate::artifacts::{
    artifact_filename, create_artifact, get_artifact, list_artifacts, publish_artifact_to_gist,
    read_artifact_content, update_artifact, ArtifactError, PublishGistError, MAX_ARTIFACTS_PER_TAB,
    MAX_ARTIFACT_BYTES, MAX_ARTIFACT_REQUEST_BODY,
};
use crate::attachments::{
    check_unstaged_quota, find_attachment, referenced_attachment_ids, resolve_attachments,
    stage_attachment, sweep_stale_uploads, StageError, MAX_ATTACHMENT_BYTES,
    MAX_UNSTAGED_ATTACHMENTS_PER_TAB,
};
use crate::config::{
    build_server_info, build_server_info_with_probes, daemon_commit, debug_dumps_root,
    ensure_config_dir, ensure_debugging_docs, ensure_dir_0700, home_dir, next_atomic_seq,
    traces_dir, ServerInfoProbeCache, SERVER_VERSION,
};
use crate::harnesses::turn::parse_optional_model_name;
use crate::log::{log_info, log_warn};
use crate::models::{get_agent_models, warm_agent_models_cache};
use crate::protocol::{
    AppCommandErrorResponse, AppCommandRequest, ArtifactsResponse, ClosedTabsResponse,
    CreateArtifactRequest, CreateTabRequest, DaemonRollbackRequest, DaemonUpdateRequest,
    DebugDumpSummary, DebugDumpUploadRequest, DebugDumpUploadResponse, DebugDumpsListResponse,
    DeleteTabResponse, ErrorResponse, FsDirectoryEntry, FsListResponse, HtmlArtifact,
    InterruptTabRequest, MessageAttachment, MessageSkillInput, OkResponse, PatchOption,
    PtyClientCommand, PtyServerControl, PublishArtifactGistRequest, PublishArtifactGistResponse,
    QueueActionResponse, ReviveTabResponse, SendMessageRequest, SendStdinRequest,
    SingleArtifactResponse, SingleTabResponse, StartTraceRequest, TabMessagesResponse, TabPatch,
    TabRecord, ToolCallResponse, UpdateArtifactRequest, UpdateTabRequest, UploadAttachmentResponse,
    WsClientMessage, WsServerEvent,
};
use crate::pty::{
    encode_output_frame, PtyManager, PtyServerEvent, PTY_DEFAULT_COLS, PTY_DEFAULT_ROWS,
};
use crate::runner::{AgentRunner, BroadcastFn};
use crate::skills::validate_skills;
use crate::store::{
    resolve_abs_path, validate_working_dir, CreateTabError, EnqueueMessageError, ReviveTabError,
    StateStore, DEFAULT_MESSAGES_PAGE_LIMIT, MAX_OPEN_TABS, MAX_QUEUED_MESSAGES_PER_TAB,
};
use crate::trace;
use crate::update::{confirm_daemon_healthy, RestartPlan, UpdateManager};
use crate::usage::get_agent_usage;
use crate::util::{lock_or_recover, now_ms, rand_hex};

const PING_INTERVAL: Duration = Duration::from_secs(25);
pub const TRACE_ROUTE: &str = "/api/debug/trace";
/// How often the counters are sampled while a trace is being recorded.
const TRACE_SAMPLE_INTERVAL: Duration = Duration::from_millis(250);
const WS_CLIENT_QUEUE_CAPACITY: usize = 256;
/// Max inbound message/frame size on `/ws` (must fit base64 screenshots & 512 KiB video chunks).
const WS_MAX_MESSAGE_BYTES: usize = 16 * 1024 * 1024;
/// Max inbound message/frame size on `/api/tabs/:id/pty` (raw keystrokes, pastes, control JSON).
const PTY_WS_MAX_MESSAGE_BYTES: usize = 256 * 1024;
const PTY_WS_WRITE_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_DEBUG_DUMP_BODY: usize = 10 * 1024 * 1024;
/// Maximum number of debug dump directories kept on disk; oldest directories are pruned on upload.
const MAX_DEBUG_DUMPS: usize = 25;

fn dump_segment_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"[^A-Za-z0-9._-]+").unwrap())
}

pub(crate) fn sanitize_dump_segment(raw: Option<&str>) -> String {
    let s = raw.unwrap_or("").trim();
    let cleaned = dump_segment_re().replace_all(s, "_");
    let trimmed = cleaned.trim_matches(['_', '.']);
    let truncated: String = trimmed.chars().take(64).collect();
    if truncated.is_empty() || truncated.contains("..") {
        rand_hex(4)
    } else {
        truncated
    }
}

fn utc_stamp(epoch_ms: i64) -> String {
    Utc.timestamp_millis_opt(epoch_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .format("%Y%m%d-%H%M%SZ")
        .to_string()
}

fn iso_ms(epoch_ms: i64) -> String {
    Utc.timestamp_millis_opt(epoch_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .format("%Y-%m-%dT%H:%M:%S%.3fZ")
        .to_string()
}

fn nonblank(v: Option<&str>) -> bool {
    v.map(|s| !s.trim().is_empty()).unwrap_or(false)
}

fn failed_debug_dump_response(safe_id: String) -> DebugDumpUploadResponse {
    DebugDumpUploadResponse {
        ok: false,
        dump_id: safe_id,
        remote_dir: String::new(),
        latest_symlink: None,
        files: Vec::new(),
    }
}

pub fn save_debug_dump(payload: &DebugDumpUploadRequest) -> DebugDumpUploadResponse {
    if ensure_config_dir().is_err() {
        return failed_debug_dump_response(sanitize_dump_segment(payload.dump_id.as_deref()));
    }
    save_debug_dump_in(&debug_dumps_root(), payload)
}

pub(crate) fn save_debug_dump_in(
    root: &Path,
    payload: &DebugDumpUploadRequest,
) -> DebugDumpUploadResponse {
    use std::os::unix::fs::DirBuilderExt;

    let safe_id = sanitize_dump_segment(payload.dump_id.as_deref());
    if ensure_dir_0700(root).is_err() {
        return failed_debug_dump_response(safe_id);
    }

    let created_at = payload.created_at.unwrap_or_else(now_ms);
    let stamp = utc_stamp(created_at);
    let mut dir_builder = fs::DirBuilder::new();
    dir_builder.mode(0o700);
    let mut created_dir: Option<(String, PathBuf)> = None;
    for _ in 0..8 {
        let candidate_name = format!("{stamp}_{safe_id}_{}", rand_hex(4));
        let candidate_path = root.join(&candidate_name);
        match dir_builder.create(&candidate_path) {
            Ok(()) => {
                created_dir = Some((candidate_name, candidate_path));
                break;
            }
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return failed_debug_dump_response(safe_id),
        }
    }
    let Some((dir_name, remote_dir)) = created_dir else {
        return failed_debug_dump_response(safe_id);
    };

    let mut files: Vec<String> = Vec::new();
    let write_file = |files: &mut Vec<String>, name: &str, bytes: &[u8]| {
        if let Ok(mut f) = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(remote_dir.join(name))
        {
            if f.write_all(bytes).is_ok() {
                files.push(name.to_string());
            }
        }
    };

    let events_ndjson = payload.events_ndjson.as_deref().unwrap_or("");
    let event_count = events_ndjson
        .lines()
        .filter(|l| !l.trim().is_empty())
        .count();
    let has_logcat = nonblank(payload.logcat.as_deref());
    let has_last_crash = nonblank(payload.last_crash.as_deref());
    let has_screenshot = nonblank(payload.screenshot_png_base64.as_deref());
    let created_at_iso = iso_ms(created_at);
    let app_version = payload
        .app_version
        .as_deref()
        .filter(|s| !s.is_empty())
        .unwrap_or("unknown");
    let device_info = payload
        .device_info
        .as_deref()
        .filter(|s| !s.is_empty())
        .unwrap_or("unknown");
    let connection_summary = payload.connection_summary.as_deref().unwrap_or("");

    let meta = json!({
        "dumpId": safe_id,
        "dirName": dir_name,
        "createdAt": created_at,
        "createdAtIso": created_at_iso,
        "note": payload.note,
        "appVersion": app_version,
        "deviceInfo": device_info,
        "connectionSummary": connection_summary,
        "eventCount": event_count,
        "hasLogcat": has_logcat,
        "hasLastCrash": has_last_crash,
        "hasScreenshot": has_screenshot,
    });
    write_file(
        &mut files,
        "meta.json",
        format!(
            "{}\n",
            serde_json::to_string_pretty(&meta).unwrap_or_default()
        )
        .as_bytes(),
    );

    if let Some(state_json) = payload
        .workspace_state_json
        .as_deref()
        .filter(|s| !s.trim().is_empty())
    {
        let formatted = match serde_json::from_str::<Value>(state_json) {
            Ok(parsed) => format!(
                "{}\n",
                serde_json::to_string_pretty(&parsed).unwrap_or_default()
            ),
            Err(_) => state_json.to_string(),
        };
        write_file(&mut files, "state.json", formatted.as_bytes());
    }

    write_file(
        &mut files,
        "events.ndjson",
        format!("{}\n", events_ndjson.trim_end()).as_bytes(),
    );
    if let Some(logcat) = payload.logcat.as_deref().filter(|s| !s.trim().is_empty()) {
        write_file(&mut files, "logcat.txt", logcat.as_bytes());
    }
    if let Some(crash) = payload
        .last_crash
        .as_deref()
        .filter(|s| !s.trim().is_empty())
    {
        write_file(&mut files, "crash.txt", crash.as_bytes());
    }
    if let Some(b64) = payload
        .screenshot_png_base64
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if let Ok(png) = base64::engine::general_purpose::STANDARD.decode(b64) {
            if !png.is_empty() {
                write_file(&mut files, "screenshot.png", &png);
            }
        }
    }

    let yes_no = |flag: bool, file: &str| {
        if flag {
            format!("yes (`{file}`)")
        } else {
            "no".to_string()
        }
    };
    let mut summary = vec![
        format!("# AgentsTerm Android Debug Dump ({safe_id})"),
        String::new(),
        format!("- **Captured (UTC):** {created_at_iso}"),
        format!("- **App Version:** {app_version}"),
        format!("- **Device:** {device_info}"),
        format!(
            "- **Connection:** {}",
            if connection_summary.is_empty() {
                "n/a"
            } else {
                connection_summary
            }
        ),
        format!("- **Buffered Events:** {event_count}"),
        format!(
            "- **Crash Trace Included:** {}",
            yes_no(has_last_crash, "crash.txt")
        ),
        format!(
            "- **Screenshot Included:** {}",
            yes_no(has_screenshot, "screenshot.png")
        ),
        format!(
            "- **Logcat Included:** {}",
            yes_no(has_logcat, "logcat.txt")
        ),
        String::new(),
    ];
    if let Some(note) = payload
        .note
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        summary.push("## User Note".to_string());
        summary.push(String::new());
        summary.push(note.to_string());
        summary.push(String::new());
    }
    summary.push("## Files in This Dump".to_string());
    for f in &files {
        summary.push(format!("- `{f}`"));
    }
    summary.push("- `summary.md`".to_string());
    summary.push(String::new());
    write_file(&mut files, "summary.md", summary.join("\n").as_bytes());

    let latest = root.join("latest");
    let latest_can_replace = match fs::symlink_metadata(&latest) {
        Ok(meta) => meta.file_type().is_symlink(),
        Err(err) => err.kind() == std::io::ErrorKind::NotFound,
    };
    let latest_symlink = if latest_can_replace {
        let tmp_link = root.join(format!(
            ".latest.tmp.{}.{}",
            std::process::id(),
            next_atomic_seq()
        ));
        let _ = fs::remove_file(&tmp_link);
        if std::os::unix::fs::symlink(&dir_name, &tmp_link).is_ok() {
            if fs::rename(&tmp_link, &latest).is_ok() {
                Some(latest.to_string_lossy().into_owned())
            } else {
                let _ = fs::remove_file(&tmp_link);
                None
            }
        } else {
            None
        }
    } else {
        None
    };

    prune_old_debug_dumps(root, MAX_DEBUG_DUMPS, Some(&dir_name));

    DebugDumpUploadResponse {
        ok: true,
        dump_id: safe_id,
        remote_dir: remote_dir.to_string_lossy().into_owned(),
        latest_symlink,
        files,
    }
}

/// Removes the oldest debug dump directories beyond `keep`, always preserving `preserve_dir`.
fn prune_old_debug_dumps(root: &Path, keep: usize, preserve_dir: Option<&str>) {
    let Ok(entries) = fs::read_dir(root) else {
        return;
    };
    let mut dirs: Vec<(String, std::path::PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if name == "latest" || name.starts_with('.') {
            continue;
        }
        let path = entry.path();
        if path.is_symlink() || !path.is_dir() {
            continue;
        }
        dirs.push((name, path));
    }
    if dirs.len() <= keep {
        return;
    }
    // Directory names begin with `YYYYMMDD-HHMMSSZ_`, so descending name order puts newest first.
    dirs.sort_by(|a, b| b.0.cmp(&a.0));
    let has_preserved = preserve_dir.is_some_and(|p| dirs.iter().any(|(n, _)| n == p));
    let other_limit = if has_preserved {
        keep.saturating_sub(1)
    } else {
        keep
    };
    let mut kept_others = 0usize;
    let mut to_remove = Vec::new();
    for (name, path) in dirs {
        if preserve_dir == Some(name.as_str()) {
            continue;
        }
        if kept_others < other_limit {
            kept_others += 1;
        } else {
            to_remove.push(path);
        }
    }
    for path in to_remove {
        let _ = fs::remove_dir_all(path);
    }
}

pub fn list_debug_dumps() -> DebugDumpsListResponse {
    let root = debug_dumps_root();
    if !root.exists() {
        return DebugDumpsListResponse {
            root: root.to_string_lossy().into_owned(),
            dumps: Vec::new(),
        };
    }
    let mut dumps: Vec<DebugDumpSummary> = Vec::new();
    if let Ok(entries) = fs::read_dir(&root) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if name == "latest" {
                continue;
            }
            let Ok(ft) = entry.file_type() else { continue };
            if !ft.is_dir() || ft.is_symlink() {
                continue;
            }
            let mut files: Vec<String> = fs::read_dir(entry.path())
                .ok()
                .map(|it| {
                    it.flatten()
                        .map(|p| p.file_name().to_string_lossy().to_string())
                        .collect()
                })
                .unwrap_or_default();
            files.sort();
            dumps.push(DebugDumpSummary {
                dir_name: name,
                remote_dir: entry.path().to_string_lossy().into_owned(),
                files,
            });
        }
    }
    dumps.sort_by(|a, b| b.dir_name.cmp(&a.dir_name));
    dumps.truncate(25);
    DebugDumpsListResponse {
        root: root.to_string_lossy().into_owned(),
        dumps,
    }
}

pub fn list_directories(requested: Option<&str>) -> FsListResponse {
    let target = match requested.map(str::trim).filter(|s| !s.is_empty()) {
        Some(r) => resolve_abs_path(r),
        None => home_dir().to_string_lossy().to_string(),
    };
    let target_path = Path::new(&target);
    let parent = target_path
        .parent()
        .filter(|p| *p != target_path)
        .map(|p| p.to_string_lossy().to_string());
    let mut directories: Vec<FsDirectoryEntry> = Vec::new();
    if let Ok(entries) = fs::read_dir(target_path) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if name.starts_with('.') {
                continue;
            }
            let p = entry.path();
            if fs::metadata(&p).map(|m| m.is_dir()).unwrap_or(false) {
                directories.push(FsDirectoryEntry {
                    name,
                    path: p.to_string_lossy().into_owned(),
                });
            }
        }
    }
    directories.sort_by(|a, b| {
        a.name
            .to_lowercase()
            .cmp(&b.name.to_lowercase())
            .then_with(|| a.name.cmp(&b.name))
    });
    let exists = target_path.is_dir();
    FsListResponse {
        path: target,
        parent,
        directories,
        exists,
    }
}

#[derive(Default)]
struct ArtifactCacheInner {
    generation: u64,
    by_tab: HashMap<String, Vec<HtmlArtifact>>,
}

/// Per-daemon cache of tab artifact listings, eliminating repeated directory scans and JSON reads
/// on `GET /api/tabs/{id}/messages` and `GET /api/tabs/{id}/artifacts`.
///
/// Every artifact mutation goes through this daemon's HTTP handlers (single-writer invariant on
/// `$AGENTSTERM_HOME`), which invalidate the affected tab entry and bump `generation` so an
/// in-flight disk scan cannot re-insert stale metadata.
#[derive(Default)]
struct TabArtifactsCache {
    inner: Mutex<ArtifactCacheInner>,
}

impl TabArtifactsCache {
    fn get(&self, tab_id: &str) -> Option<Vec<HtmlArtifact>> {
        lock_or_recover(&self.inner).by_tab.get(tab_id).cloned()
    }

    fn generation(&self) -> u64 {
        lock_or_recover(&self.inner).generation
    }

    fn insert_if_current(&self, tab_id: String, expected_gen: u64, items: Vec<HtmlArtifact>) {
        let mut inner = lock_or_recover(&self.inner);
        if inner.generation == expected_gen {
            inner.by_tab.insert(tab_id, items);
        }
    }

    fn seed_empty(&self, tab_id: String) {
        let mut inner = lock_or_recover(&self.inner);
        inner.generation += 1;
        inner.by_tab.insert(tab_id, Vec::new());
    }

    fn invalidate(&self, tab_id: &str) {
        let mut inner = lock_or_recover(&self.inner);
        inner.generation += 1;
        inner.by_tab.remove(tab_id);
    }

    fn invalidate_many(&self, tab_ids: &[String]) {
        if tab_ids.is_empty() {
            return;
        }
        let mut inner = lock_or_recover(&self.inner);
        inner.generation += 1;
        for id in tab_ids {
            inner.by_tab.remove(id);
        }
    }
}

struct WsClientHandle {
    tx: mpsc::Sender<String>,
    evicted: Arc<AtomicBool>,
    disconnect: Arc<Notify>,
}

struct AppState {
    host: String,
    token_hash: Option<[u8; 32]>,
    store: StateStore,
    app_state: AppStateBroker,
    runner: AgentRunner,
    pty: PtyManager,
    update_manager: Arc<UpdateManager>,
    info_probe_cache: Arc<ServerInfoProbeCache>,
    artifacts_cache: TabArtifactsCache,
    ws_shutdown: tokio::sync::watch::Receiver<bool>,
    ws_clients: Mutex<HashMap<u64, WsClientHandle>>,
}

fn sha256_bytes(input: &[u8]) -> [u8; 32] {
    let digest = Sha256::digest(input);
    let mut out = [0u8; 32];
    out.copy_from_slice(&digest);
    out
}

pub(crate) fn token_digest(token: &str) -> Option<[u8; 32]> {
    if token.is_empty() {
        return None;
    }
    Some(sha256_bytes(token.as_bytes()))
}

fn ct_eq_32(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    std::hint::black_box(diff) == 0
}

pub(crate) fn is_authorized_request(expected_hash: Option<[u8; 32]>, headers: &HeaderMap) -> bool {
    let Some(expected) = expected_hash else {
        return false;
    };
    let Some(auth) = headers
        .get(axum::http::header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
    else {
        return false;
    };
    let Some(provided) = auth.strip_prefix("Bearer ") else {
        return false;
    };
    let provided_hash = sha256_bytes(provided.as_bytes());
    ct_eq_32(&expected, &provided_hash)
}

impl AppState {
    fn authorized(&self, headers: &HeaderMap) -> bool {
        is_authorized_request(self.token_hash, headers)
    }

    fn broadcast_raw(&self, raw: String) {
        let mut span = trace::span("ws.broadcast");
        span.arg_int("bytes", raw.len() as i64);
        let mut dropped = Vec::new();
        {
            let mut clients = lock_or_recover(&self.ws_clients);
            span.arg_int("clients", clients.len() as i64);
            clients.retain(|id, client| match client.tx.try_send(raw.clone()) {
                Ok(()) => true,
                Err(mpsc::error::TrySendError::Full(_)) => {
                    log_warn(&format!(
                        "Disconnecting lagging /ws client c{id} (outbound queue full at {WS_CLIENT_QUEUE_CAPACITY})"
                    ));
                    client.evicted.store(true, Ordering::Release);
                    client.disconnect.notify_one();
                    dropped.push(*id);
                    false
                }
                Err(mpsc::error::TrySendError::Closed(_)) => {
                    client.evicted.store(true, Ordering::Release);
                    client.disconnect.notify_one();
                    dropped.push(*id);
                    false
                }
            });
        }
        for id in dropped {
            self.app_state.remove_socket(id);
        }
    }
    fn broadcast_event(&self, event: &WsServerEvent) {
        if let Ok(raw) = serde_json::to_string(event) {
            self.broadcast_raw(raw);
        }
    }

    async fn server_info(&self) -> crate::protocol::ServerInfo {
        if let Some(probes) = self.info_probe_cache.get_fresh() {
            return build_server_info_with_probes(Some(&self.host), &probes);
        }
        let host = self.host.clone();
        let cache = Arc::clone(&self.info_probe_cache);
        tokio::task::spawn_blocking(move || {
            let probes = cache.get_or_probe();
            build_server_info_with_probes(Some(&host), &probes)
        })
        .await
        .unwrap_or_else(|_| build_server_info(None))
    }

    async fn list_tab_artifacts(&self, tab_id: &str) -> Vec<HtmlArtifact> {
        if let Some(cached) = self.artifacts_cache.get(tab_id) {
            return cached;
        }
        let expected_gen = self.artifacts_cache.generation();
        let tid = tab_id.to_string();
        let loaded = tokio::task::spawn_blocking(move || {
            let _span = trace::span("artifacts.list");
            list_artifacts(&tid)
        })
        .await
        .unwrap_or_default();
        self.artifacts_cache
            .insert_if_current(tab_id.to_string(), expected_gen, loaded.clone());
        loaded
    }
}

fn unauthorized() -> Response {
    (
        StatusCode::UNAUTHORIZED,
        Json(ErrorResponse::new("Invalid bearer token")),
    )
        .into_response()
}

fn json_status<T: Serialize>(status: StatusCode, val: T) -> Response {
    (status, Json(val)).into_response()
}

fn error_status(status: StatusCode, message: impl Into<String>) -> Response {
    json_status(status, ErrorResponse::new(message))
}

pub(crate) fn is_json_content_type(headers: &HeaderMap) -> bool {
    let mut values = headers.get_all(axum::http::header::CONTENT_TYPE).iter();
    let Some(first) = values.next() else {
        return false;
    };
    if values.next().is_some() {
        return false;
    }
    let Ok(raw) = first.to_str() else {
        return false;
    };
    let media_type = raw.split(';').next().unwrap_or("").trim();
    media_type.eq_ignore_ascii_case("application/json")
}

pub(crate) fn reject_non_json_content_type(
    headers: &HeaderMap,
    has_body: bool,
) -> Result<(), Box<Response>> {
    if (has_body || headers.contains_key(axum::http::header::CONTENT_TYPE))
        && !is_json_content_type(headers)
    {
        return Err(Box::new(error_status(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "Content-Type must be application/json",
        )));
    }
    Ok(())
}

fn parse_optional_json<T: DeserializeOwned + Default>(
    headers: &HeaderMap,
    body: &[u8],
) -> Result<T, Box<Response>> {
    let is_empty = body.iter().all(|b| b.is_ascii_whitespace());
    reject_non_json_content_type(headers, !is_empty)?;
    if is_empty {
        return Ok(T::default());
    }
    serde_json::from_slice::<Option<T>>(body)
        .map(Option::unwrap_or_default)
        .map_err(|err| {
            Box::new(error_status(
                StatusCode::BAD_REQUEST,
                format!("Invalid JSON body: {err}"),
            ))
        })
}

fn parse_required_json<T: DeserializeOwned>(
    headers: &HeaderMap,
    body: &[u8],
) -> Result<T, Box<Response>> {
    let is_empty = body.iter().all(|b| b.is_ascii_whitespace());
    reject_non_json_content_type(headers, !is_empty)?;
    serde_json::from_slice::<T>(body).map_err(|err| {
        Box::new(error_status(
            StatusCode::BAD_REQUEST,
            format!("Invalid JSON body: {err}"),
        ))
    })
}

pub(crate) fn check_browser_origin_headers(headers: &HeaderMap) -> Option<Response> {
    if headers.contains_key(axum::http::header::ORIGIN) {
        return Some(error_status(
            StatusCode::FORBIDDEN,
            "Browser cross-origin requests are not allowed",
        ));
    }
    for value in headers.get_all("sec-fetch-site") {
        let Ok(raw) = value.to_str() else {
            return Some(error_status(
                StatusCode::FORBIDDEN,
                "Browser cross-origin requests are not allowed",
            ));
        };
        let site = raw.trim();
        if site.eq_ignore_ascii_case("cross-site") || site.eq_ignore_ascii_case("same-site") {
            return Some(error_status(
                StatusCode::FORBIDDEN,
                "Browser cross-origin requests are not allowed",
            ));
        }
    }
    None
}

async fn reject_browser_origin(req: Request, next: Next) -> Response {
    if let Some(resp) = check_browser_origin_headers(req.headers()) {
        return resp;
    }
    next.run(req).await
}

async fn get_info(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(StatusCode::OK, st.server_info().await)
}

async fn get_daemon_update(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(StatusCode::OK, st.update_manager.status_async().await)
}

async fn post_daemon_update(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let req: DaemonUpdateRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    if req.has_custom_url() {
        return json_status(
            StatusCode::BAD_REQUEST,
            ErrorResponse::with_code(
                "Custom release URLs are not allowed via HTTP",
                "custom_url_not_allowed",
            ),
        );
    }

    match st
        .update_manager
        .start_update(
            req.version.as_deref(),
            req.expected_hash.as_deref(),
            req.when_busy.as_deref(),
            req.force.unwrap_or(false),
        )
        .await
    {
        Ok((code, payload)) => {
            let status = StatusCode::from_u16(code).unwrap_or(StatusCode::ACCEPTED);
            json_status(status, payload)
        }
        Err(err) => {
            let status =
                StatusCode::from_u16(err.http_status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            json_status(status, err.to_json())
        }
    }
}

async fn delete_daemon_update(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    match st.update_manager.cancel_update().await {
        Ok(payload) => json_status(StatusCode::OK, payload),
        Err(err) => {
            let status =
                StatusCode::from_u16(err.http_status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            json_status(status, err.to_json())
        }
    }
}

async fn post_daemon_rollback(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let req: DaemonRollbackRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    match st
        .update_manager
        .start_rollback(req.when_busy.as_deref())
        .await
    {
        Ok(payload) => json_status(StatusCode::ACCEPTED, payload),
        Err(err) => {
            let status =
                StatusCode::from_u16(err.http_status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            json_status(status, err.to_json())
        }
    }
}

async fn get_models(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(agent): AxumPath<String>,
    Query(params): Query<HashMap<String, String>>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let refresh = matches!(
        params.get("refresh").map(String::as_str),
        Some("1" | "true")
    );
    json_status(StatusCode::OK, get_agent_models(&agent, refresh).await)
}

async fn get_usage(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(agent): AxumPath<String>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(StatusCode::OK, get_agent_usage(&agent).await)
}

async fn get_fs(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    Query(params): Query<HashMap<String, String>>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let req_path = params.get("path").cloned();
    let res = tokio::task::spawn_blocking(move || list_directories(req_path.as_deref()))
        .await
        .unwrap_or_else(|_| FsListResponse {
            path: "/".to_string(),
            parent: None,
            directories: Vec::new(),
            exists: false,
        });
    json_status(StatusCode::OK, res)
}

async fn get_dumps(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let res = tokio::task::spawn_blocking(list_debug_dumps)
        .await
        .unwrap_or_else(|_| DebugDumpsListResponse {
            root: String::new(),
            dumps: Vec::new(),
        });
    json_status(StatusCode::OK, res)
}

async fn post_dumps(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let req: DebugDumpUploadRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    match tokio::task::spawn_blocking(move || save_debug_dump(&req)).await {
        Ok(res) => json_status(StatusCode::OK, res),
        Err(_) => json_status(StatusCode::OK, OkResponse { ok: false }),
    }
}

async fn get_app_status(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    st.app_state.wait_for_hello().await;
    json_status(StatusCode::OK, st.app_state.status())
}

async fn post_app_command(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let req: AppCommandRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let command = req.command.as_deref().map(str::trim).unwrap_or("");
    let args = req
        .args
        .filter(Value::is_object)
        .unwrap_or_else(|| json!({}));
    let timeout_ms = req.timeout_ms.unwrap_or(DEFAULT_COMMAND_TIMEOUT_MS);

    match st.app_state.request(command, args, timeout_ms).await {
        Ok(res) => json_status(StatusCode::OK, res),
        Err(err) => {
            let status =
                StatusCode::from_u16(err.http_status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            json_status(
                status,
                AppCommandErrorResponse {
                    ok: false,
                    code: err.code.to_string(),
                    error: err.message,
                },
            )
        }
    }
}

async fn get_tabs(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(StatusCode::OK, st.store.list_tabs())
}

async fn post_tabs(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let req: CreateTabRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let Some(agent) = req.agent.as_deref().filter(|s| !s.is_empty()) else {
        return error_status(StatusCode::BAD_REQUEST, "Missing required field: agent");
    };
    let model = match req.model.as_deref() {
        Some(raw) => match parse_optional_model_name(raw) {
            Ok(parsed) => parsed,
            Err(err) => return error_status(StatusCode::BAD_REQUEST, err),
        },
        None => None,
    };
    let tab = match st.store.create_tab(
        agent,
        req.title.as_deref(),
        req.cwd.as_deref(),
        req.permission_mode.as_deref(),
        model.as_deref(),
        req.system_prompt.as_deref(),
        req.shell_mode.as_deref(),
    ) {
        Ok(tab) => tab,
        Err(CreateTabError::InvalidCwd(err)) | Err(CreateTabError::InvalidShellMode(err)) => {
            return error_status(StatusCode::BAD_REQUEST, err);
        }
        Err(CreateTabError::OpenTabLimitReached) => {
            return error_status(
                StatusCode::CONFLICT,
                format!("The limit is {MAX_OPEN_TABS} open tabs. Close a tab to make room."),
            );
        }
    };
    st.artifacts_cache.seed_empty(tab.id.clone());
    st.broadcast_event(&WsServerEvent::TabCreated { tab: tab.clone() });
    json_status(StatusCode::OK, SingleTabResponse { tab })
}

async fn patch_tab(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Some(existing) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    let req: UpdateTabRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };

    let mut patch = TabPatch::default();
    if let Some(title) = req
        .title
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        patch.title = Some(title.to_string());
    }
    let mut cwd_changed = false;
    if let Some(cwd) = req.cwd.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        match validate_working_dir(cwd) {
            Ok(valid) => {
                cwd_changed = valid != existing.cwd;
                patch.cwd = Some(valid);
            }
            Err(err) => {
                return error_status(StatusCode::BAD_REQUEST, err);
            }
        }
    }
    if let Some(pm) = req
        .permission_mode
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        patch.permission_mode = Some(pm.to_string());
    }
    match req.model {
        PatchOption::Absent => {}
        PatchOption::Null => patch.model = Some(None),
        PatchOption::Value(s) => match parse_optional_model_name(&s) {
            Ok(parsed) => patch.model = Some(parsed),
            Err(err) => return error_status(StatusCode::BAD_REQUEST, err),
        },
    }
    let mut system_prompt_changed = false;
    match req.system_prompt {
        PatchOption::Absent => {}
        PatchOption::Null => {
            system_prompt_changed = existing.system_prompt.is_some();
            patch.system_prompt = Some(None);
        }
        PatchOption::Value(s) => {
            let new_sp = if existing.is_shell() {
                None
            } else {
                let trimmed = s.trim();
                (!trimmed.is_empty()).then(|| trimmed.to_string())
            };
            system_prompt_changed = new_sp != existing.system_prompt;
            patch.system_prompt = Some(new_sp);
        }
    }
    if let Some(status_s) = req.status.as_deref() {
        if matches!(status_s, "done" | "idle")
            && !st.runner.is_running(&tab_id)
            && !existing.is_shell()
        {
            patch.status = Some(status_s.to_string());
            patch.status_detail = Some(if status_s == "done" {
                Some("Task finished".to_string())
            } else {
                None
            });
        }
    }

    if let Some(updated) = st.store.update_tab(&tab_id, patch) {
        if system_prompt_changed {
            st.runner.mark_system_prompt_updated(&tab_id);
        }
        if cwd_changed && existing.is_shell() && !st.runner.is_running(&tab_id) {
            st.runner.reset_shell_session(&tab_id);
        }
        st.broadcast_event(&WsServerEvent::TabUpdated {
            tab: updated.clone(),
        });
        json_status(StatusCode::OK, SingleTabResponse { tab: updated })
    } else {
        error_status(StatusCode::NOT_FOUND, "Tab not found")
    }
}

async fn delete_tab(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    st.runner.kill_if_running(&tab_id);
    let (closed_tab, pruned_tab_ids) = st.store.delete_tab(&tab_id).unzip();
    let pruned_tab_ids = pruned_tab_ids.unwrap_or_default();
    st.artifacts_cache.invalidate(&tab_id);
    st.artifacts_cache.invalidate_many(&pruned_tab_ids);
    st.pty.kill_and_remove(&tab_id);
    st.broadcast_event(&WsServerEvent::TabDeleted {
        tab_id,
        closed_tab: closed_tab.clone(),
        pruned_tab_ids: pruned_tab_ids.clone(),
    });
    json_status(
        StatusCode::OK,
        DeleteTabResponse {
            ok: true,
            closed_tab,
            pruned_tab_ids,
        },
    )
}

async fn get_closed_tabs(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(
        StatusCode::OK,
        ClosedTabsResponse {
            closed_tabs: st.store.list_closed_tabs(),
        },
    )
}

async fn post_revive_closed_tab(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if let Err(resp) = reject_non_json_content_type(&headers, false) {
        return *resp;
    }
    match st.store.revive_tab(&tab_id) {
        Ok(tab) => {
            let page =
                st.store
                    .get_messages_page(&tab_id, None, None, Some(DEFAULT_MESSAGES_PAGE_LIMIT));
            let messages = page.messages.iter().map(|m| m.to_wire_summary()).collect();
            let artifacts = st.list_tab_artifacts(&tab_id).await;
            st.broadcast_event(&WsServerEvent::TabCreated { tab: tab.clone() });
            json_status(
                StatusCode::OK,
                ReviveTabResponse {
                    tab,
                    messages,
                    artifacts,
                    has_more: page.has_more,
                    total_count: page.total_count,
                },
            )
        }
        Err(ReviveTabError::OpenTabLimitReached) => error_status(
            StatusCode::CONFLICT,
            format!("The limit is {MAX_OPEN_TABS} open tabs. Close a tab to make room."),
        ),
        Err(ReviveTabError::NotFound) => {
            error_status(StatusCode::NOT_FOUND, "Closed tab not found or expired")
        }
    }
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct TabMessagesQuery {
    #[serde(default)]
    after: Option<String>,
    #[serde(default)]
    before: Option<String>,
    #[serde(default)]
    limit: Option<usize>,
}

async fn get_tab_messages(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    Query(query): Query<TabMessagesQuery>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    let page = st.store.get_messages_page(
        &tab_id,
        query.after.as_deref(),
        query.before.as_deref(),
        query.limit,
    );
    let messages = page.messages.iter().map(|m| m.to_wire_summary()).collect();
    let artifacts = st.list_tab_artifacts(&tab_id).await;
    json_status(
        StatusCode::OK,
        TabMessagesResponse {
            tab,
            messages,
            artifacts,
            has_more: page.has_more,
            total_count: page.total_count,
            incremental: page.incremental,
        },
    )
}

async fn get_tab_message_tool_call(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, message_id, tool_id)): AxumPath<(String, String, String)>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let Some(tool_call) = st.store.get_tool_call(&tab_id, &message_id, &tool_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tool call not found");
    };
    json_status(StatusCode::OK, ToolCallResponse { tool_call })
}

async fn post_tab_messages(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if tab.is_pty_shell() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Interactive PTY tabs use the PTY WebSocket stream",
        );
    }
    let req: SendMessageRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let text = req.text.as_deref().map(str::trim).unwrap_or("");
    let attachments = match message_attachments(&tab, req.attachments.as_deref().unwrap_or(&[])) {
        Ok(found) => found,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    let skills = match message_skills(&tab, req.skills.as_deref().unwrap_or(&[])) {
        Ok(found) => found,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    if text.is_empty() && attachments.is_empty() {
        return error_status(StatusCode::BAD_REQUEST, "Message text cannot be empty");
    }
    match st.runner.submit_message(
        &tab,
        text,
        req.override_permission_mode.as_deref(),
        &attachments,
        &skills,
    ) {
        Ok(result) => json_status(StatusCode::OK, result),
        Err(EnqueueMessageError::QueueFull) => error_status(
            StatusCode::CONFLICT,
            format!(
                "This tab already has {MAX_QUEUED_MESSAGES_PER_TAB} queued messages. Wait for them to send or remove one."
            ),
        ),
        Err(EnqueueMessageError::NotFound) => error_status(StatusCode::NOT_FOUND, "Tab not found"),
    }
}

/// Resolves the attachment ids a message refers to into the images staged for its tab.
fn message_attachments(
    tab: &TabRecord,
    items: &[String],
) -> Result<Vec<MessageAttachment>, String> {
    let attachments = resolve_attachments(&tab.id, items)?;
    if !attachments.is_empty() && tab.is_shell() {
        return Err("Shell tabs cannot receive images".to_string());
    }
    Ok(attachments)
}

/// Validates per-message skills and rejects them on shell tabs.
fn message_skills(
    tab: &TabRecord,
    items: &[MessageSkillInput],
) -> Result<Vec<MessageSkillInput>, String> {
    let skills = validate_skills(items)?;
    if !skills.is_empty() && tab.is_shell() {
        return Err("Shell tabs cannot use skills".to_string());
    }
    Ok(skills)
}

async fn post_tab_attachment(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if tab.is_shell() {
        return error_status(StatusCode::BAD_REQUEST, "Shell tabs cannot receive images");
    }
    let referenced = referenced_attachment_ids(&tab, &st.store.get_messages(&tab_id));
    let staged = tokio::task::spawn_blocking(move || {
        sweep_stale_uploads(&tab_id, &referenced);
        check_unstaged_quota(&tab_id, &referenced)?;
        stage_attachment(&tab_id, &body)
    })
    .await
    .unwrap_or_else(|e| Err(StageError::Io(e.to_string())));
    match staged {
        Ok(attachment) => json_status(StatusCode::OK, UploadAttachmentResponse { attachment }),
        Err(StageError::Empty) => error_status(StatusCode::BAD_REQUEST, "The image is empty"),
        Err(StageError::TooLarge) => error_status(
            StatusCode::PAYLOAD_TOO_LARGE,
            format!(
                "Images can be at most {} MB",
                MAX_ATTACHMENT_BYTES / (1024 * 1024)
            ),
        ),
        Err(StageError::UnsupportedType) => error_status(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "Unsupported image format. Use PNG, JPEG, GIF, WebP or BMP.",
        ),
        Err(StageError::TooManyStaged) => error_status(
            StatusCode::CONFLICT,
            format!(
                "This tab already has {MAX_UNSTAGED_ATTACHMENTS_PER_TAB} unsent images. Send or clear them before attaching more."
            ),
        ),
        Err(StageError::Io(reason)) => {
            log_warn(&format!("Failed to store an image attachment: {reason}"));
            error_status(
                StatusCode::INTERNAL_SERVER_ERROR,
                "The VM could not store the image",
            )
        }
    }
}

async fn get_tab_attachment(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, attachment_id)): AxumPath<(String, String)>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let loaded = tokio::task::spawn_blocking(move || {
        let found = find_attachment(&tab_id, &attachment_id)?;
        let bytes = fs::read(found.path.as_deref()?).ok()?;
        Some((found.mime_type, bytes))
    })
    .await
    .ok()
    .flatten();
    match loaded {
        Some((mime, bytes)) => (
            StatusCode::OK,
            [
                (axum::http::header::CONTENT_TYPE, mime),
                // An attachment never changes once stored, so the app may keep it.
                (
                    axum::http::header::CACHE_CONTROL,
                    "private, max-age=31536000, immutable".to_string(),
                ),
            ],
            bytes,
        )
            .into_response(),
        None => error_status(StatusCode::NOT_FOUND, "Attachment not found"),
    }
}

async fn get_tab_artifacts(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let artifacts = st.list_tab_artifacts(&tab_id).await;
    json_status(StatusCode::OK, ArtifactsResponse { artifacts })
}

async fn post_tab_artifact(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let req: CreateArtifactRequest = match parse_required_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let Some(html) = req.html else {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Field 'html' is required and must be a string",
        );
    };
    let title = req.title;
    let explicit_message_id = req.message_id.and_then(|s| {
        let trimmed = s.trim();
        (!trimmed.is_empty()).then(|| trimmed.to_string())
    });
    let resolved_message_id = explicit_message_id.or_else(|| st.runner.active_message_id(&tab_id));

    let tid_for_create = tab_id.clone();
    let msg_id_for_create = resolved_message_id.clone();
    let created = tokio::task::spawn_blocking(move || {
        create_artifact(
            &tid_for_create,
            &html,
            title.as_deref(),
            msg_id_for_create.as_deref(),
        )
    })
    .await
    .unwrap_or_else(|e| Err(ArtifactError::Io(e.to_string())));

    match created {
        Ok(artifact) => {
            st.artifacts_cache.invalidate(&tab_id);
            if let Some(ref mid) = resolved_message_id {
                st.runner
                    .attach_artifact_to_message(&tab_id, mid, artifact.clone());
            }
            st.broadcast_event(&WsServerEvent::ArtifactCreated {
                tab_id,
                artifact: artifact.clone(),
            });
            json_status(StatusCode::OK, SingleArtifactResponse { artifact })
        }
        Err(ArtifactError::Empty) => {
            error_status(StatusCode::BAD_REQUEST, "Artifact HTML cannot be empty")
        }
        Err(ArtifactError::TooLarge) => error_status(
            StatusCode::PAYLOAD_TOO_LARGE,
            format!(
                "Artifact HTML exceeds the {} MB limit",
                MAX_ARTIFACT_BYTES / (1024 * 1024)
            ),
        ),
        Err(ArtifactError::LimitReached) => error_status(
            StatusCode::CONFLICT,
            format!("A tab can store at most {MAX_ARTIFACTS_PER_TAB} HTML artifacts"),
        ),
        Err(ArtifactError::InvalidTab | ArtifactError::NotFound) => {
            error_status(StatusCode::NOT_FOUND, "Tab not found")
        }
        Err(ArtifactError::Io(reason)) => {
            log_warn(&format!("Failed to store HTML artifact: {reason}"));
            error_status(
                StatusCode::INTERNAL_SERVER_ERROR,
                "The VM could not store the HTML artifact",
            )
        }
    }
}

async fn get_tab_artifact(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, artifact_id)): AxumPath<(String, String)>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let found = tokio::task::spawn_blocking(move || get_artifact(&tab_id, &artifact_id))
        .await
        .ok()
        .flatten();
    match found {
        Some(artifact) => json_status(StatusCode::OK, SingleArtifactResponse { artifact }),
        None => error_status(StatusCode::NOT_FOUND, "Artifact not found"),
    }
}

async fn put_tab_artifact(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, artifact_id)): AxumPath<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let req: UpdateArtifactRequest = match parse_required_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let Some(html) = req.html else {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Field 'html' is required and must be a string",
        );
    };
    let title = req.title;
    let explicit_message_id = req.message_id.and_then(|s| {
        let trimmed = s.trim();
        (!trimmed.is_empty()).then(|| trimmed.to_string())
    });
    // The reply being written now also shows the updated artifact, so the user sees the new
    // version next to the message that announces it instead of only on the original message.
    let reply_message_id = explicit_message_id.or_else(|| st.runner.active_message_id(&tab_id));

    let tid_for_update = tab_id.clone();
    let updated = tokio::task::spawn_blocking(move || {
        update_artifact(&tid_for_update, &artifact_id, &html, title.as_deref())
    })
    .await
    .unwrap_or_else(|e| Err(ArtifactError::Io(e.to_string())));

    match updated {
        Ok(artifact) => {
            st.artifacts_cache.invalidate(&tab_id);
            st.runner.refresh_artifact_in_messages(&tab_id, &artifact);
            if let Some(ref mid) = reply_message_id {
                st.runner
                    .attach_artifact_to_message(&tab_id, mid, artifact.clone());
            }
            st.broadcast_event(&WsServerEvent::ArtifactUpdated {
                tab_id,
                artifact: artifact.clone(),
            });
            json_status(StatusCode::OK, SingleArtifactResponse { artifact })
        }
        Err(ArtifactError::Empty) => {
            error_status(StatusCode::BAD_REQUEST, "Artifact HTML cannot be empty")
        }
        Err(ArtifactError::TooLarge) => error_status(
            StatusCode::PAYLOAD_TOO_LARGE,
            format!(
                "Artifact HTML exceeds the {} MB limit",
                MAX_ARTIFACT_BYTES / (1024 * 1024)
            ),
        ),
        Err(ArtifactError::NotFound | ArtifactError::InvalidTab | ArtifactError::LimitReached) => {
            error_status(StatusCode::NOT_FOUND, "Artifact not found")
        }
        Err(ArtifactError::Io(reason)) => {
            log_warn(&format!("Failed to update HTML artifact: {reason}"));
            error_status(
                StatusCode::INTERNAL_SERVER_ERROR,
                "The VM could not store the HTML artifact",
            )
        }
    }
}

async fn get_tab_artifact_content(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, artifact_id)): AxumPath<(String, String)>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let aid_for_slug = artifact_id.clone();
    let loaded = tokio::task::spawn_blocking(move || read_artifact_content(&tab_id, &artifact_id))
        .await
        .ok()
        .flatten();
    match loaded {
        Some((meta, bytes)) => {
            let title = if meta.title.is_empty() {
                "HTML Artifact"
            } else {
                meta.title.as_str()
            };
            let filename = artifact_filename(title, &aid_for_slug);
            (
                StatusCode::OK,
                [
                    (
                        axum::http::header::CONTENT_TYPE,
                        "text/html; charset=utf-8".to_string(),
                    ),
                    (
                        axum::http::header::X_CONTENT_TYPE_OPTIONS,
                        "nosniff".to_string(),
                    ),
                    (
                        axum::http::header::CONTENT_SECURITY_POLICY,
                        "sandbox; default-src 'none'".to_string(),
                    ),
                    (
                        axum::http::header::CONTENT_DISPOSITION,
                        format!("attachment; filename=\"{filename}\""),
                    ),
                    (
                        axum::http::header::CACHE_CONTROL,
                        // `artifact update` can replace the HTML, so clients must revalidate.
                        "private, no-cache".to_string(),
                    ),
                ],
                bytes,
            )
                .into_response()
        }
        None => error_status(StatusCode::NOT_FOUND, "Artifact not found"),
    }
}

async fn post_tab_artifact_publish_gist(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, artifact_id)): AxumPath<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let req: PublishArtifactGistRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let force = req.force.unwrap_or(false);

    match publish_artifact_to_gist(&tab_id, &artifact_id, force).await {
        Ok((artifact, already_published)) => {
            if !already_published {
                st.artifacts_cache.invalidate(&tab_id);
                st.info_probe_cache.invalidate();
                if let Some(mid) = artifact.message_id.as_deref().filter(|s| !s.is_empty()) {
                    st.runner
                        .attach_artifact_to_message(&tab_id, mid, artifact.clone());
                }
                st.runner.refresh_artifact_in_messages(&tab_id, &artifact);
                st.broadcast_event(&WsServerEvent::ArtifactUpdated {
                    tab_id,
                    artifact: artifact.clone(),
                });
            }
            let gist_id = artifact.gist_id.clone();
            let gist_url = artifact.gist_url.clone();
            json_status(
                StatusCode::OK,
                PublishArtifactGistResponse {
                    artifact,
                    gist_id,
                    gist_url,
                    already_published,
                },
            )
        }
        Err(PublishGistError::NotFound) => {
            error_status(StatusCode::NOT_FOUND, "Artifact not found")
        }
        Err(PublishGistError::GhNotInstalled) => {
            st.info_probe_cache.invalidate();
            json_status(
                StatusCode::SERVICE_UNAVAILABLE,
                ErrorResponse::with_code(
                    "GitHub CLI (gh) is not installed on the VM",
                    "gh_not_installed",
                ),
            )
        }
        Err(PublishGistError::GhNotAuthenticated) => {
            st.info_probe_cache.invalidate();
            json_status(
                StatusCode::SERVICE_UNAVAILABLE,
                ErrorResponse::with_code(
                    "GitHub CLI (gh) is not authenticated on the VM. Run `gh auth login` first.",
                    "gh_not_authenticated",
                ),
            )
        }
        Err(PublishGistError::Failed(msg)) => json_status(
            StatusCode::BAD_GATEWAY,
            ErrorResponse::with_code(msg, "gist_publish_failed"),
        ),
    }
}

async fn delete_tab_queue_item(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, item_id)): AxumPath<(String, String)>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let updated = st.runner.remove_queued_message(&tab_id, &item_id);
    json_status(
        StatusCode::OK,
        QueueActionResponse {
            ok: true,
            tab: updated,
        },
    )
}

/// Opens a terminal tab, in the agent tab's folder, that runs the agent CLI's sign-in command.
async fn post_tab_sign_in(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if let Err(resp) = reject_non_json_content_type(&headers, false) {
        return *resp;
    }
    let Some(agent_tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    let Some(harness) = crate::harnesses::get(&agent_tab.agent) else {
        return error_status(
            StatusCode::BAD_REQUEST,
            "This tab has no agent to sign in to",
        );
    };
    let title = format!("Sign in · {}", harness.label());
    let tab = match st.store.create_tab(
        "shell",
        Some(&title),
        Some(&agent_tab.cwd),
        None,
        None,
        None,
        Some("pty"),
    ) {
        Ok(tab) => tab,
        Err(CreateTabError::InvalidCwd(err)) | Err(CreateTabError::InvalidShellMode(err)) => {
            return error_status(StatusCode::BAD_REQUEST, err);
        }
        Err(CreateTabError::OpenTabLimitReached) => {
            return error_status(
                StatusCode::CONFLICT,
                format!("The limit is {MAX_OPEN_TABS} open tabs. Close a tab to make room."),
            );
        }
    };
    st.pty
        .set_startup_command(&tab.id, harness.sign_in_command());
    st.artifacts_cache.seed_empty(tab.id.clone());
    st.broadcast_event(&WsServerEvent::TabCreated { tab: tab.clone() });
    json_status(StatusCode::OK, SingleTabResponse { tab })
}

async fn post_tab_interrupt(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if tab.is_pty_shell() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Interactive PTY tabs use the PTY WebSocket stream",
        );
    }
    let req: InterruptTabRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let attachments = match message_attachments(&tab, req.attachments.as_deref().unwrap_or(&[])) {
        Ok(found) => found,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    let skills = match message_skills(&tab, req.skills.as_deref().unwrap_or(&[])) {
        Ok(found) => found,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    let process_queue = req.process_queue.unwrap_or(false);
    let text = req.text.as_deref().map(str::trim).filter(|s| !s.is_empty());
    if !skills.is_empty() && text.is_none() && attachments.is_empty() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Skills require message text or an image attachment",
        );
    }
    if let Err(err) = st.runner.interrupt(
        &tab_id,
        process_queue,
        text,
        req.override_permission_mode.as_deref(),
        &attachments,
        &skills,
    ) {
        return match err {
            EnqueueMessageError::QueueFull => error_status(
                StatusCode::CONFLICT,
                format!(
                    "This tab already has {MAX_QUEUED_MESSAGES_PER_TAB} queued messages. Wait for them to send or remove one."
                ),
            ),
            EnqueueMessageError::NotFound => error_status(StatusCode::NOT_FOUND, "Tab not found"),
        };
    }
    json_status(
        StatusCode::OK,
        QueueActionResponse {
            ok: true,
            tab: st.store.get_tab(&tab_id),
        },
    )
}

async fn post_tab_stdin(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if tab.is_pty_shell() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Interactive PTY tabs use the PTY WebSocket stream",
        );
    }
    let req: SendStdinRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let data = req.data.as_deref();
    let eof = req.eof.unwrap_or(false);
    let has_data = data.map(|s| !s.is_empty()).unwrap_or(false);
    if !has_data && !eof {
        return error_status(StatusCode::BAD_REQUEST, "Provide stdin data or eof: true");
    }
    match st.runner.send_stdin(&tab_id, data, eof).await {
        Ok(()) => json_status(StatusCode::OK, OkResponse { ok: true }),
        Err(err) => error_status(StatusCode::CONFLICT, err),
    }
}

async fn post_tab_read(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    if let Err(resp) = reject_non_json_content_type(&headers, false) {
        return *resp;
    }
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let patch = TabPatch {
        unread: Some(false),
        ..Default::default()
    };
    if let Some(updated) = st.store.update_tab(&tab_id, patch) {
        st.broadcast_event(&WsServerEvent::TabUpdated { tab: updated });
    }
    json_status(StatusCode::OK, OkResponse { ok: true })
}

async fn ws_handler(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    ws: WebSocketUpgrade,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    ws.max_message_size(WS_MAX_MESSAGE_BYTES)
        .max_frame_size(WS_MAX_MESSAGE_BYTES)
        .on_upgrade(move |socket| handle_ws(st, socket))
}

async fn handle_ws(st: Arc<AppState>, mut socket: WebSocket) {
    let (tx, mut rx) = mpsc::channel::<String>(WS_CLIENT_QUEUE_CAPACITY);
    let evicted = Arc::new(AtomicBool::new(false));
    let disconnect = Arc::new(Notify::new());

    let listing = st.store.list_tabs();
    let server_info = st.server_info().await;
    let rates = st.store.throughput_rates();
    let snapshot = WsServerEvent::Snapshot {
        server: server_info,
        tabs: listing.tabs,
        active_tab_id: listing.active_tab_id,
        closed_tabs: listing.closed_tabs,
        throughput: rates,
        ts: now_ms(),
    };
    let Ok(snapshot_text) = serde_json::to_string(&snapshot) else {
        return;
    };
    if tx.try_send(snapshot_text).is_err() {
        return;
    }

    let client_id = st.app_state.add_socket(tx.clone());
    lock_or_recover(&st.ws_clients).insert(
        client_id,
        WsClientHandle {
            tx,
            evicted: evicted.clone(),
            disconnect: disconnect.clone(),
        },
    );

    let mut ping_interval = tokio::time::interval(PING_INTERVAL);
    ping_interval.tick().await; // skip immediate tick
    let mut ws_shutdown = st.ws_shutdown.clone();
    loop {
        if *ws_shutdown.borrow() || evicted.load(Ordering::Acquire) {
            break;
        }
        tokio::select! {
            changed = ws_shutdown.changed() => {
                if changed.is_err() || *ws_shutdown.borrow() {
                    break;
                }
            }
            _ = disconnect.notified() => {
                break;
            }
            maybe_out = rx.recv() => {
                match maybe_out {
                    Some(text) => {
                        if ws_send_with_timeout(&mut socket, Message::Text(text.into())).await.is_err() {
                            break;
                        }
                    }
                    None => break,
                }
            }
            _ = ping_interval.tick() => {
                if ws_send_with_timeout(&mut socket, Message::Ping(Vec::new().into())).await.is_err() {
                    break;
                }
            }
            maybe_msg = socket.recv() => {
                match maybe_msg {
                    Some(Ok(Message::Text(text))) => {
                        if let Ok(msg) = serde_json::from_str::<WsClientMessage>(&text) {
                            if let Some(unhandled) = st.app_state.handle_parsed_message(client_id, msg) {
                                handle_ws_client_message(&st, unhandled).await;
                            }
                        }
                    }
                    Some(Ok(Message::Close(_))) | None => break,
                    Some(Err(_)) => break,
                    _ => {}
                }
            }
        }
    }

    let _ = tokio::time::timeout(Duration::from_secs(2), socket.close()).await;
    lock_or_recover(&st.ws_clients).remove(&client_id);
    st.app_state.remove_socket(client_id);
}

async fn handle_ws_client_message(st: &Arc<AppState>, msg: WsClientMessage) {
    let WsClientMessage::SendStdin { tab_id, data, eof } = msg else {
        return;
    };
    let tab_id = tab_id.trim();
    if tab_id.is_empty() {
        return;
    }
    let data = data.as_deref();
    let has_data = data.map(|s| !s.is_empty()).unwrap_or(false);
    if !has_data && !eof {
        return;
    }
    if st.store.get_tab(tab_id).is_some() {
        let _ = st.runner.send_stdin(tab_id, data, eof).await;
    }
}

async fn pty_ws_handler(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    Query(params): Query<HashMap<String, String>>,
    ws: WebSocketUpgrade,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if !tab.is_pty_shell() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Tab is not an interactive PTY shell tab",
        );
    }
    let cwd = if tab.cwd.trim().is_empty() {
        home_dir().to_string_lossy().to_string()
    } else {
        tab.cwd
    };
    let after_seq = params
        .get("afterSeq")
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(0);
    let client_session_id = params
        .get("sessionId")
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let cols = params
        .get("cols")
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(PTY_DEFAULT_COLS);
    let rows = params
        .get("rows")
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(PTY_DEFAULT_ROWS);
    let restart_on_connect = matches!(
        params.get("restart").map(String::as_str),
        Some("1" | "true")
    );

    ws.max_message_size(PTY_WS_MAX_MESSAGE_BYTES)
        .max_frame_size(PTY_WS_MAX_MESSAGE_BYTES)
        .on_upgrade(move |socket| {
            handle_pty_ws(
                st,
                socket,
                tab_id,
                cwd,
                client_session_id,
                after_seq,
                cols,
                rows,
                restart_on_connect,
            )
        })
}

async fn ws_send_with_timeout(socket: &mut WebSocket, msg: Message) -> Result<(), ()> {
    tokio::time::timeout(PTY_WS_WRITE_TIMEOUT, socket.send(msg))
        .await
        .map_err(|_| ())?
        .map_err(|_| ())
}

async fn send_pty_control(socket: &mut WebSocket, frame: &PtyServerControl) -> Result<(), ()> {
    let text = serde_json::to_string(frame).map_err(|_| ())?;
    ws_send_with_timeout(socket, Message::Text(text.into())).await
}

#[allow(clippy::too_many_arguments)]
async fn handle_pty_ws(
    st: Arc<AppState>,
    mut socket: WebSocket,
    tab_id: String,
    cwd: String,
    client_session_id: Option<String>,
    after_seq: u64,
    cols: u16,
    rows: u16,
    restart_on_connect: bool,
) {
    let Some(current_tab) = st.store.get_tab(&tab_id).filter(TabRecord::is_pty_shell) else {
        let _ = send_pty_control(
            &mut socket,
            &PtyServerControl::Error {
                error: "Tab not found".to_string(),
            },
        )
        .await;
        let _ = socket.close().await;
        return;
    };
    let effective_cwd = if current_tab.cwd.trim().is_empty() {
        cwd
    } else {
        current_tab.cwd
    };

    let spawn_result = if restart_on_connect {
        st.pty.restart(&tab_id, &effective_cwd, cols, rows)
    } else {
        st.pty.get_or_spawn(&tab_id, &effective_cwd, cols, rows)
    };
    let mut session = match spawn_result {
        Ok(s) => s,
        Err(err) => {
            let _ = send_pty_control(&mut socket, &PtyServerControl::Error { error: err }).await;
            let _ = socket.close().await;
            return;
        }
    };

    // Guard against a concurrent DELETE /api/tabs/:id racing with spawn/insert.
    if st
        .store
        .get_tab(&tab_id)
        .filter(TabRecord::is_pty_shell)
        .is_none()
    {
        st.pty.kill_and_remove(&tab_id);
        let _ = socket.close().await;
        return;
    }

    let mut snap = if restart_on_connect {
        session.attach(None, 0)
    } else {
        session.attach(client_session_id.as_deref(), after_seq)
    };
    if send_pty_attach_replay(&mut socket, &mut snap)
        .await
        .is_err()
    {
        session.detach(snap.subscriber_id);
        return;
    }

    let mut ping_interval = tokio::time::interval(PING_INTERVAL);
    ping_interval.tick().await;
    let mut ws_shutdown = st.ws_shutdown.clone();

    loop {
        if *ws_shutdown.borrow() {
            break;
        }
        tokio::select! {
            changed = ws_shutdown.changed() => {
                if changed.is_err() || *ws_shutdown.borrow() {
                    break;
                }
            }
            maybe_ev = snap.rx.recv() => {
                match maybe_ev {
                    Some(PtyServerEvent::Output { start_seq, data }) => {
                        let frame = encode_output_frame(start_seq, &data);
                        if ws_send_with_timeout(&mut socket, Message::Binary(frame.into())).await.is_err() {
                            break;
                        }
                    }
                    Some(PtyServerEvent::Exit { exit_code, signal }) => {
                        if send_pty_control(
                            &mut socket,
                            &PtyServerControl::Exit { exit_code, signal },
                        )
                        .await
                        .is_err()
                        {
                            break;
                        }
                    }
                    None => break,
                }
            }
            _ = ping_interval.tick() => {
                if ws_send_with_timeout(&mut socket, Message::Ping(Vec::new().into())).await.is_err() {
                    break;
                }
            }
            maybe_in = socket.next() => {
                match maybe_in {
                    Some(Ok(Message::Binary(bytes))) => {
                        // Raw PTY input is never logged or persisted.
                        let _ = session.write_input(bytes.to_vec());
                    }
                    Some(Ok(Message::Text(text))) => {
                        let Ok(cmd) = serde_json::from_str::<PtyClientCommand>(&text) else {
                            continue;
                        };
                        match cmd {
                            PtyClientCommand::Resize { cols: c, rows: r } => {
                                let _ = session.resize(c, r);
                            }
                            PtyClientCommand::Restart { cols, rows } => {
                                let (cur_cols, cur_rows) = session.dimensions();
                                let new_cols = cols.unwrap_or(cur_cols);
                                let new_rows = rows.unwrap_or(cur_rows);
                                session.detach(snap.subscriber_id);
                                let Some(tab) = st.store.get_tab(&tab_id).filter(TabRecord::is_pty_shell) else {
                                    let _ = send_pty_control(
                                        &mut socket,
                                        &PtyServerControl::Error {
                                            error: "Tab not found".to_string(),
                                        },
                                    )
                                    .await;
                                    break;
                                };
                                let restart_cwd = if tab.cwd.trim().is_empty() {
                                    home_dir().to_string_lossy().to_string()
                                } else {
                                    tab.cwd
                                };
                                match st.pty.restart(&tab_id, &restart_cwd, new_cols, new_rows) {
                                    Ok(new_sess) => {
                                        if st.store.get_tab(&tab_id).filter(TabRecord::is_pty_shell).is_none() {
                                            st.pty.kill_and_remove(&tab_id);
                                            break;
                                        }
                                        session = new_sess;
                                        snap = session.attach(None, 0);
                                        if send_pty_attach_replay(&mut socket, &mut snap).await.is_err()
                                        {
                                            break;
                                        }
                                    }
                                    Err(err) => {
                                        let _ = send_pty_control(
                                            &mut socket,
                                            &PtyServerControl::Error { error: err },
                                        )
                                        .await;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    Some(Ok(Message::Close(_))) | None => break,
                    Some(Ok(_)) => {}
                    Some(Err(_)) => break,
                }
            }
        }
    }

    session.detach(snap.subscriber_id);
}

async fn send_pty_attach_replay(
    socket: &mut WebSocket,
    snap: &mut crate::pty::PtyAttachSnapshot,
) -> Result<(), ()> {
    send_pty_control(
        socket,
        &PtyServerControl::Ready {
            session_id: snap.session_id.clone(),
            cols: snap.cols,
            rows: snap.rows,
            base_seq: snap.base_seq,
            next_seq: snap.next_seq,
            replay_from: snap.replay_from,
            truncated: snap.truncated,
            running: snap.running,
            exit_code: snap.exit_code,
            signal: snap.exit_signal,
        },
    )
    .await?;
    for (chunk_seq, chunk) in std::mem::take(&mut snap.replay_chunks) {
        let frame = encode_output_frame(chunk_seq, &chunk);
        ws_send_with_timeout(socket, Message::Binary(frame.into())).await?;
    }
    send_pty_control(socket, &PtyServerControl::ReplayEnd { seq: snap.next_seq }).await?;
    if !snap.running {
        send_pty_control(
            socket,
            &PtyServerControl::Exit {
                exit_code: snap.exit_code,
                signal: snap.exit_signal,
            },
        )
        .await?;
    }
    Ok(())
}

/// Records the request as a span named after the route template, never the concrete path.
async fn trace_http_request(req: Request, next: Next) -> Response {
    if !trace::enabled() {
        return next.run(req).await;
    }
    let route = req
        .extensions()
        .get::<MatchedPath>()
        .map_or("unmatched", MatchedPath::as_str);
    if route == TRACE_ROUTE {
        // Requests that control the recording would only add noise.
        return next.run(req).await;
    }
    let mut span = trace::async_span("http", format!("{} {route}", req.method()));
    let response = next.run(req).await;
    span.arg_int("status", i64::from(response.status().as_u16()));
    response
}

fn resident_memory_bytes() -> Option<i64> {
    let statm = fs::read_to_string("/proc/self/statm").ok()?;
    let pages: i64 = statm.split_whitespace().nth(1)?.parse().ok()?;
    // SAFETY: sysconf has no preconditions.
    let page_size = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    Some(pages * page_size)
}

impl AppState {
    fn sample_trace_counters(&self) {
        if let Some(bytes) = resident_memory_bytes() {
            trace::counter("memory.rss_bytes", bytes);
        }
        trace::counter("ws.clients", lock_or_recover(&self.ws_clients).len() as i64);
        trace::counter("turns.active", self.runner.active_tab_ids().len() as i64);
        trace::counter("tabs.open", self.store.list_tabs().tabs.len() as i64);
    }
}

/// Samples the counters until the recording that was running when it was called ends.
fn spawn_trace_sampler(st: Arc<AppState>) {
    let Some(recording) = trace::recording_id() else {
        return;
    };
    tokio::spawn(async move {
        while trace::recording_id() == Some(recording) {
            st.sample_trace_counters();
            tokio::time::sleep(TRACE_SAMPLE_INTERVAL).await;
        }
    });
}

/// Starts recording a Perfetto trace into `dir` (default: the daemon's `traces` folder).
async fn post_debug_trace(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let req: StartTraceRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let dir = match req.dir {
        None => traces_dir(),
        Some(dir) if Path::new(&dir).is_absolute() => dir.into(),
        Some(_) => return error_status(StatusCode::BAD_REQUEST, "dir must be an absolute path"),
    };
    let started = tokio::task::spawn_blocking(move || trace::start(&dir)).await;
    match started {
        Ok(Ok(path)) => {
            log_info(&format!("Recording a trace to {}", path.display()));
            spawn_trace_sampler(st);
            json_status(StatusCode::OK, json!({ "path": path }))
        }
        Ok(Err(trace::StartError::AlreadyRecording(path))) => json_status(
            StatusCode::CONFLICT,
            json!({
                "error": format!("A trace is already being recorded to {}", path.display()),
                "path": path,
            }),
        ),
        Ok(Err(trace::StartError::Io(message))) => {
            error_status(StatusCode::INTERNAL_SERVER_ERROR, message)
        }
        Err(_) => error_status(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Failed to start the trace",
        ),
    }
}

/// Stops the recording and reports the finished trace file.
async fn delete_debug_trace(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    match tokio::task::spawn_blocking(trace::stop).await {
        Ok(Some(summary)) => {
            log_info(&format!("Saved a trace to {}", summary.path.display()));
            json_status(
                StatusCode::OK,
                json!({
                    "path": summary.path,
                    "events": summary.events,
                    "dropped": summary.dropped,
                    "bytes": summary.bytes,
                }),
            )
        }
        Ok(None) => error_status(StatusCode::CONFLICT, "No trace is being recorded"),
        Err(_) => error_status(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Failed to stop the trace",
        ),
    }
}

async fn not_found() -> Response {
    error_status(StatusCode::NOT_FOUND, "Unknown endpoint")
}

fn build_router(state: Arc<AppState>) -> Router {
    Router::new()
        .route("/ws", get(ws_handler))
        .route("/api/info", get(get_info))
        .route(
            "/api/daemon/update",
            get(get_daemon_update)
                .post(post_daemon_update)
                .delete(delete_daemon_update),
        )
        .route("/api/daemon/rollback", post(post_daemon_rollback))
        .route("/api/agents/{agent}/models", get(get_models))
        .route("/api/agents/{agent}/usage", get(get_usage))
        .route("/api/fs", get(get_fs))
        .route(
            "/api/debug/dumps",
            get(get_dumps)
                .post(post_dumps)
                .layer(DefaultBodyLimit::max(MAX_DEBUG_DUMP_BODY)),
        )
        .route(
            TRACE_ROUTE,
            post(post_debug_trace).delete(delete_debug_trace),
        )
        .route("/api/app/status", get(get_app_status))
        .route(
            "/api/app/command",
            // `artifact_preview` carries a whole HTML artifact in its arguments.
            post(post_app_command).layer(DefaultBodyLimit::max(MAX_ARTIFACT_REQUEST_BODY)),
        )
        .route("/api/tabs", get(get_tabs).post(post_tabs))
        .route("/api/tabs/closed", get(get_closed_tabs))
        .route("/api/tabs/closed/{id}/revive", post(post_revive_closed_tab))
        .route("/api/tabs/{id}", patch(patch_tab).delete(delete_tab))
        .route(
            "/api/tabs/{id}/messages",
            get(get_tab_messages).post(post_tab_messages),
        )
        .route(
            "/api/tabs/{id}/messages/{message}/tools/{tool}",
            get(get_tab_message_tool_call),
        )
        .route(
            "/api/tabs/{id}/attachments",
            // The limit sits just above the cap so an oversized image gets the JSON error.
            post(post_tab_attachment).layer(DefaultBodyLimit::max(MAX_ATTACHMENT_BYTES + 1)),
        )
        .route(
            "/api/tabs/{id}/attachments/{attachment}",
            get(get_tab_attachment),
        )
        .route(
            "/api/tabs/{id}/artifacts",
            get(get_tab_artifacts)
                .post(post_tab_artifact)
                .layer(DefaultBodyLimit::max(MAX_ARTIFACT_REQUEST_BODY)),
        )
        .route(
            "/api/tabs/{id}/artifacts/{artifact}",
            get(get_tab_artifact)
                .put(put_tab_artifact)
                .layer(DefaultBodyLimit::max(MAX_ARTIFACT_REQUEST_BODY)),
        )
        .route(
            "/api/tabs/{id}/artifacts/{artifact}/content",
            get(get_tab_artifact_content),
        )
        .route(
            "/api/tabs/{id}/artifacts/{artifact}/publish-gist",
            post(post_tab_artifact_publish_gist),
        )
        .route("/api/tabs/{id}/queue/{item}", delete(delete_tab_queue_item))
        .route("/api/tabs/{id}/interrupt", post(post_tab_interrupt))
        .route("/api/tabs/{id}/sign-in", post(post_tab_sign_in))
        .route("/api/tabs/{id}/stdin", post(post_tab_stdin))
        .route("/api/tabs/{id}/pty", get(pty_ws_handler))
        .route("/api/tabs/{id}/read", post(post_tab_read))
        .fallback(not_found)
        .layer(axum::middleware::from_fn(reject_browser_origin))
        .layer(axum::middleware::from_fn(trace_http_request))
        .with_state(state)
}

pub async fn run_daemon(
    host: String,
    port: u16,
    token: String,
    trace_dir: Option<PathBuf>,
) -> Result<Option<RestartPlan>, String> {
    if token.trim().is_empty() {
        return Err("Bearer token must not be empty".to_string());
    }
    // Started first so that the trace covers startup.
    let trace_path = match trace_dir.as_deref().map(trace::start) {
        Some(Ok(path)) => Some(path),
        Some(Err(trace::StartError::Io(message))) => return Err(message),
        Some(Err(trace::StartError::AlreadyRecording(_))) | None => None,
    };
    ensure_debugging_docs();
    warm_agent_models_cache();

    let store = StateStore::new();
    let app_state = AppStateBroker::new();
    let (restart_tx, restart_rx) = tokio::sync::oneshot::channel::<RestartPlan>();
    let (ws_shutdown_tx, ws_shutdown_rx) = tokio::sync::watch::channel(false);
    let restart_tx_cell = Mutex::new(Some(restart_tx));

    let state = Arc::new_cyclic(|weak: &std::sync::Weak<AppState>| {
        let weak_b = weak.clone();
        let broadcast: BroadcastFn = Arc::new(move |ev: WsServerEvent| {
            if let Some(st) = weak_b.upgrade() {
                st.broadcast_event(&ev);
            }
        });
        let runner = AgentRunner::new(store.clone(), Arc::clone(&broadcast));
        let tx = lock_or_recover(&restart_tx_cell)
            .take()
            .expect("restart_tx already taken");
        let update_manager = UpdateManager::new(
            host.clone(),
            port,
            trace_dir.clone(),
            runner.clone(),
            broadcast,
            tx,
        );
        AppState {
            host: host.clone(),
            token_hash: token_digest(&token),
            store: store.clone(),
            app_state: app_state.clone(),
            runner,
            pty: PtyManager::new(),
            update_manager,
            info_probe_cache: Arc::new(ServerInfoProbeCache::default()),
            artifacts_cache: TabArtifactsCache::default(),
            ws_shutdown: ws_shutdown_rx.clone(),
            ws_clients: Mutex::new(HashMap::new()),
        }
    });

    let update_mgr_idle = Arc::clone(&state.update_manager);
    state.runner.set_on_idle(Arc::new(move || {
        update_mgr_idle.on_runner_idle();
    }));

    spawn_trace_sampler(state.clone());
    let app = build_router(state.clone());

    let bind_addr = format!("{host}:{port}");
    let addr: SocketAddr = bind_addr
        .parse()
        .map_err(|e| format!("Invalid bind address {bind_addr}: {e}"))?;
    let listener = TcpListener::bind(addr)
        .await
        .map_err(|e| format!("Failed to bind {bind_addr}: {e}"))?;

    // Confirm any pending self-update now that StateStore + TcpListener are healthy.
    confirm_daemon_healthy();

    let commit = daemon_commit();
    let short_commit: String = commit.chars().take(12).collect();
    log_info(&format!(
        "AgentsTerm daemon v{SERVER_VERSION} (rust, commit {short_commit}, pid {}) listening on http://{host}:{port} (auth=bearer)",
        std::process::id()
    ));
    // Tools read the line above as the first line of output, so this one comes after it.
    if let Some(path) = &trace_path {
        log_info(&format!("Recording a trace to {}", path.display()));
    }

    let restart_plan: Arc<Mutex<Option<RestartPlan>>> = Arc::new(Mutex::new(None));
    let restart_plan_shutdown = Arc::clone(&restart_plan);
    let state_shutdown = state.clone();
    let shutdown_signal = async move {
        let mut sigterm =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()).ok();
        let reason = tokio::select! {
            _ = tokio::signal::ctrl_c() => "SIGINT",
            _ = async {
                if let Some(ref mut s) = sigterm {
                    s.recv().await;
                } else {
                    std::future::pending::<()>().await;
                }
            } => "SIGTERM",
            res = restart_rx => {
                if let Ok(plan) = res {
                    *lock_or_recover(&restart_plan_shutdown) = Some(plan);
                    "daemon update restart"
                } else {
                    std::future::pending::<&'static str>().await
                }
            }
        };
        log_warn(&format!(
            "Received {reason}; shutting down AgentsTerm daemon"
        ));
        let _ = ws_shutdown_tx.send(true);
        state_shutdown.runner.shutdown_active_turns(reason).await;
        state_shutdown.pty.shutdown_all();
        if let Err(err) = state_shutdown.store.save_now_async().await {
            log_warn(&format!("Shutdown store flush failed: {err}"));
        }
    };

    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal)
        .await
        .map_err(|e| format!("Server error: {e}"))?;

    // Requests already in flight can still mutate the store during graceful shutdown.
    state
        .store
        .save_now_async()
        .await
        .map_err(|e| format!("Final store flush failed: {e}"))?;
    // The trace ends with the process. A restarted daemon given --trace-dir starts a new file.
    if let Ok(Some(summary)) = tokio::task::spawn_blocking(trace::stop).await {
        log_info(&format!("Saved a trace to {}", summary.path.display()));
    }
    let plan = lock_or_recover(&restart_plan).take();
    if plan.is_some() {
        log_info("AgentsTerm daemon stopped for in-place execv restart");
    } else {
        log_info("AgentsTerm daemon stopped");
    }
    Ok(plan)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::http::HeaderValue;

    #[test]
    fn empty_token_never_authorizes_requests() {
        let mut headers = HeaderMap::new();
        assert!(!is_authorized_request(token_digest(""), &headers));

        headers.insert("authorization", HeaderValue::from_static("Bearer "));
        assert!(!is_authorized_request(token_digest(""), &headers));
    }

    #[test]
    fn bearer_token_constant_time_auth() {
        let expected = token_digest("secret-tok_123");
        let mut headers = HeaderMap::new();
        assert!(!is_authorized_request(expected, &headers));

        headers.insert(
            "authorization",
            HeaderValue::from_static("Basic c2VjcmV0LXRva18xMjM="),
        );
        assert!(!is_authorized_request(expected, &headers));

        headers.insert(
            "authorization",
            HeaderValue::from_static("bearer secret-tok_123"),
        );
        assert!(!is_authorized_request(expected, &headers));

        headers.insert(
            "authorization",
            HeaderValue::from_static("Bearer secret-tok_124"),
        );
        assert!(!is_authorized_request(expected, &headers));

        headers.insert(
            "authorization",
            HeaderValue::from_static("Bearer secret-tok_1234"),
        );
        assert!(!is_authorized_request(expected, &headers));

        headers.insert(
            "authorization",
            HeaderValue::from_static("Bearer secret-tok_123"),
        );
        assert!(is_authorized_request(expected, &headers));

        // Constant-time digest helper directly checks all 32 bytes.
        let a = sha256_bytes(b"token-a");
        let mut b = a;
        assert!(ct_eq_32(&a, &b));
        b[31] ^= 0x01;
        assert!(!ct_eq_32(&a, &b));
        let mut c = a;
        c[0] ^= 0x80;
        assert!(!ct_eq_32(&a, &c));
    }

    #[test]
    fn browser_origin_and_cross_site_headers_return_403() {
        let empty = HeaderMap::new();
        assert!(check_browser_origin_headers(&empty).is_none());

        for origin in ["https://evil.example", "http://localhost:3000", "null", ""] {
            let mut h = HeaderMap::new();
            h.insert("origin", HeaderValue::from_str(origin).unwrap());
            let resp =
                check_browser_origin_headers(&h).expect("Origin header must be rejected with 403");
            assert_eq!(resp.status(), StatusCode::FORBIDDEN);
        }

        for site in ["cross-site", "Cross-Site", "same-site", " same-site "] {
            let mut h = HeaderMap::new();
            h.insert("sec-fetch-site", HeaderValue::from_str(site).unwrap());
            let resp = check_browser_origin_headers(&h)
                .expect("cross-site / same-site Sec-Fetch-Site must be rejected with 403");
            assert_eq!(resp.status(), StatusCode::FORBIDDEN);
        }

        for allowed_site in ["none", "same-origin"] {
            let mut h = HeaderMap::new();
            h.insert(
                "sec-fetch-site",
                HeaderValue::from_str(allowed_site).unwrap(),
            );
            assert!(check_browser_origin_headers(&h).is_none());
        }
    }

    #[test]
    fn json_content_type_enforcement_returns_415_on_non_json() {
        let mut ok_plain = HeaderMap::new();
        ok_plain.insert("content-type", HeaderValue::from_static("application/json"));
        assert!(is_json_content_type(&ok_plain));

        let mut ok_charset = HeaderMap::new();
        ok_charset.insert(
            "content-type",
            HeaderValue::from_static("Application/JSON; charset=utf-8"),
        );
        assert!(is_json_content_type(&ok_charset));

        for bad in [
            "text/plain",
            "text/plain; charset=utf-8",
            "application/x-www-form-urlencoded",
            "multipart/form-data; boundary=xyz",
            "application/json-patch+json",
            "",
        ] {
            let mut h = HeaderMap::new();
            h.insert("content-type", HeaderValue::from_str(bad).unwrap());
            assert!(!is_json_content_type(&h), "should reject {bad}");
            let err = parse_optional_json::<CreateTabRequest>(&h, br#"{"agent":"shell"}"#)
                .expect_err("non-JSON Content-Type should fail");
            assert_eq!(err.status(), StatusCode::UNSUPPORTED_MEDIA_TYPE);
        }

        // Missing Content-Type is rejected for non-empty JSON bodies, allowed for empty bodies.
        let no_ct = HeaderMap::new();
        let err = parse_optional_json::<CreateTabRequest>(&no_ct, br#"{"agent":"shell"}"#)
            .expect_err("missing Content-Type on non-empty body should 415");
        assert_eq!(err.status(), StatusCode::UNSUPPORTED_MEDIA_TYPE);
        assert!(parse_optional_json::<CreateTabRequest>(&no_ct, b"").is_ok());
        assert!(parse_optional_json::<CreateTabRequest>(&no_ct, b"   \n").is_ok());

        // Valid JSON with charset succeeds.
        let req = parse_optional_json::<CreateTabRequest>(&ok_charset, br#"{"agent":"shell"}"#)
            .expect("application/json; charset=utf-8 should succeed");
        assert_eq!(req.agent.as_deref(), Some("shell"));
    }

    #[tokio::test]
    async fn run_daemon_rejects_empty_token() {
        let err = run_daemon("127.0.0.1".to_string(), 7599, "   ".to_string(), None)
            .await
            .expect_err("empty token should be rejected");
        assert!(err.contains("Bearer token"), "unexpected error: {err}");
    }

    #[tokio::test]
    async fn broadcast_raw_evicts_slow_ws_subscriber_cleanly() {
        let tmp = std::env::temp_dir().join(format!(
            "agentsterm-ws-bound-test-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&tmp).unwrap();
        let store = StateStore::open_in(tmp.clone());
        let app_state = AppStateBroker::new();
        let (_ws_shutdown_tx, ws_shutdown_rx) = tokio::sync::watch::channel(false);
        let (restart_tx, _restart_rx) = tokio::sync::oneshot::channel();
        let noop_broadcast: BroadcastFn = Arc::new(|_| {});
        let runner = AgentRunner::new(store.clone(), Arc::clone(&noop_broadcast));
        let update_manager = UpdateManager::new(
            "127.0.0.1".to_string(),
            7599,
            None,
            runner.clone(),
            noop_broadcast,
            restart_tx,
        );
        let state = AppState {
            host: "127.0.0.1".to_string(),
            token_hash: token_digest("secret"),
            store,
            app_state: app_state.clone(),
            runner,
            pty: PtyManager::new(),
            update_manager,
            info_probe_cache: Arc::new(ServerInfoProbeCache::default()),
            artifacts_cache: TabArtifactsCache::default(),
            ws_shutdown: ws_shutdown_rx,
            ws_clients: Mutex::new(HashMap::new()),
        };

        // Slow client never reads from `_slow_rx`.
        let (slow_tx, _slow_rx) = mpsc::channel::<String>(WS_CLIENT_QUEUE_CAPACITY);
        let slow_evicted = Arc::new(AtomicBool::new(false));
        let slow_disconnect = Arc::new(Notify::new());
        let slow_id = app_state.add_socket(slow_tx.clone());
        lock_or_recover(&state.ws_clients).insert(
            slow_id,
            WsClientHandle {
                tx: slow_tx,
                evicted: slow_evicted.clone(),
                disconnect: slow_disconnect.clone(),
            },
        );

        // Fast client drains as messages arrive.
        let (fast_tx, mut fast_rx) = mpsc::channel::<String>(WS_CLIENT_QUEUE_CAPACITY);
        let fast_evicted = Arc::new(AtomicBool::new(false));
        let fast_disconnect = Arc::new(Notify::new());
        let fast_id = app_state.add_socket(fast_tx.clone());
        lock_or_recover(&state.ws_clients).insert(
            fast_id,
            WsClientHandle {
                tx: fast_tx,
                evicted: fast_evicted.clone(),
                disconnect: fast_disconnect,
            },
        );

        let drain_task = tokio::spawn(async move {
            let mut count = 0usize;
            while fast_rx.recv().await.is_some() {
                count += 1;
                if count == WS_CLIENT_QUEUE_CAPACITY + 5 {
                    break;
                }
            }
            count
        });

        let notified = slow_disconnect.notified();
        tokio::pin!(notified);
        for i in 0..(WS_CLIENT_QUEUE_CAPACITY + 5) {
            state.broadcast_raw(format!(r#"{{"seq":{i}}}"#));
            tokio::task::yield_now().await;
        }

        tokio::time::timeout(Duration::from_secs(2), notified)
            .await
            .expect("slow client disconnect notify should fire");
        assert!(slow_evicted.load(Ordering::Acquire));
        assert!(!fast_evicted.load(Ordering::Acquire));
        assert!(!lock_or_recover(&state.ws_clients).contains_key(&slow_id));
        assert!(lock_or_recover(&state.ws_clients).contains_key(&fast_id));
        assert_eq!(app_state.status().connected_clients, 1);
        assert_eq!(drain_task.await.unwrap(), WS_CLIENT_QUEUE_CAPACITY + 5);

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn prune_old_debug_dumps_keeps_newest_preserves_target_and_ignores_symlink() {
        let root = std::env::temp_dir().join(format!(
            "agentsterm-dump-prune-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&root).unwrap();
        let names = [
            "20260101-000001Z_a",
            "20260101-000002Z_b",
            "20260101-000003Z_c",
            "20260101-000004Z_d",
            "20260101-000005Z_e",
        ];
        for n in names {
            fs::create_dir_all(root.join(n)).unwrap();
        }
        fs::create_dir_all(root.join(".hidden")).unwrap();
        std::os::unix::fs::symlink("20260101-000005Z_e", root.join("latest")).unwrap();

        // Keep 3, preserving an older entry to verify preserve_dir is never removed.
        prune_old_debug_dumps(&root, 3, Some("20260101-000001Z_a"));

        assert!(root.join("20260101-000001Z_a").is_dir());
        assert!(!root.join("20260101-000002Z_b").exists());
        assert!(!root.join("20260101-000003Z_c").exists());
        assert!(root.join("20260101-000004Z_d").is_dir());
        assert!(root.join("20260101-000005Z_e").is_dir());
        assert!(root.join(".hidden").is_dir());
        assert!(root.join("latest").symlink_metadata().is_ok());

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn tab_artifacts_cache_hits_invalidates_and_rejects_stale_scans() {
        let cache = TabArtifactsCache::default();
        let sample = HtmlArtifact {
            id: "art_0123456789abcdef".to_string(),
            tab_id: "tab_a".to_string(),
            message_id: None,
            title: "Chart".to_string(),
            mime_type: "text/html".to_string(),
            bytes: 42,
            sha256: None,
            created_at: 1,
            updated_at: None,
            gist_id: None,
            gist_url: None,
        };

        assert!(cache.get("tab_a").is_none());
        cache.seed_empty("tab_a".to_string());
        assert_eq!(cache.get("tab_a"), Some(Vec::new()));

        let gen_before_invalidation = cache.generation();
        cache.invalidate("tab_a");
        assert!(cache.get("tab_a").is_none());

        // A stale scan that started before invalidation must not repopulate the cache.
        cache.insert_if_current("tab_a".to_string(), gen_before_invalidation, Vec::new());
        assert!(cache.get("tab_a").is_none());

        // A fresh scan at the current generation populates the cache.
        let current_gen = cache.generation();
        cache.insert_if_current("tab_a".to_string(), current_gen, vec![sample.clone()]);
        assert_eq!(cache.get("tab_a"), Some(vec![sample.clone()]));

        cache.seed_empty("tab_b".to_string());
        cache.invalidate_many(&["tab_a".to_string(), "tab_b".to_string()]);
        assert!(cache.get("tab_a").is_none());
        assert!(cache.get("tab_b").is_none());
    }

    #[tokio::test]
    async fn tab_create_and_patch_validate_model_names() {
        let tmp = std::env::temp_dir().join(format!(
            "agentsterm-model-val-test-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&tmp).unwrap();
        let store = StateStore::open_in(tmp.clone());
        let app_state = AppStateBroker::new();
        let (_ws_shutdown_tx, ws_shutdown_rx) = tokio::sync::watch::channel(false);
        let (restart_tx, _restart_rx) = tokio::sync::oneshot::channel();
        let noop_broadcast: BroadcastFn = Arc::new(|_| {});
        let runner = AgentRunner::new(store.clone(), Arc::clone(&noop_broadcast));
        let update_manager = UpdateManager::new(
            "127.0.0.1".to_string(),
            7599,
            None,
            runner.clone(),
            noop_broadcast,
            restart_tx,
        );
        let state = Arc::new(AppState {
            host: "127.0.0.1".to_string(),
            token_hash: token_digest("secret"),
            store,
            app_state,
            runner,
            pty: PtyManager::new(),
            update_manager,
            info_probe_cache: Arc::new(ServerInfoProbeCache::default()),
            artifacts_cache: TabArtifactsCache::default(),
            ws_shutdown: ws_shutdown_rx,
            ws_clients: Mutex::new(HashMap::new()),
        });
        let mut headers = HeaderMap::new();
        headers.insert("authorization", HeaderValue::from_static("Bearer secret"));
        headers.insert("content-type", HeaderValue::from_static("application/json"));

        // Invalid model names on POST /api/tabs must return 400 Bad Request.
        for bad_model in [
            "--dangerously-skip-permissions",
            "-m",
            "opus\n--bad",
            "opus\0",
            "opus bad",
        ] {
            let body = serde_json::to_vec(&json!({
                "agent": "claude",
                "cwd": tmp.to_string_lossy(),
                "model": bad_model,
            }))
            .unwrap();
            let resp = post_tabs(State(state.clone()), headers.clone(), body.into()).await;
            assert_eq!(
                resp.status(),
                StatusCode::BAD_REQUEST,
                "POST /api/tabs should reject invalid model {bad_model:?}"
            );
        }

        // Valid model name succeeds on POST /api/tabs.
        let ok_body = serde_json::to_vec(&json!({
            "agent": "claude",
            "cwd": tmp.to_string_lossy(),
            "model": "claude-opus-5-5[1m]",
        }))
        .unwrap();
        let ok_resp = post_tabs(State(state.clone()), headers.clone(), ok_body.into()).await;
        assert_eq!(ok_resp.status(), StatusCode::OK);
        let tab_id = state.store.list_tabs().tabs[0].id.clone();
        assert_eq!(
            state.store.get_tab(&tab_id).unwrap().model.as_deref(),
            Some("claude-opus-5-5[1m]")
        );

        // Invalid model names on PATCH /api/tabs/{id} must return 400 and leave tab.model intact.
        for bad_model in ["--bad", "-x", "gpt\n5", "gpt\x005", "gpt 5"] {
            let body = serde_json::to_vec(&json!({ "model": bad_model })).unwrap();
            let resp = patch_tab(
                State(state.clone()),
                headers.clone(),
                AxumPath(tab_id.clone()),
                body.into(),
            )
            .await;
            assert_eq!(
                resp.status(),
                StatusCode::BAD_REQUEST,
                "PATCH /api/tabs/{{id}} should reject invalid model {bad_model:?}"
            );
        }
        assert_eq!(
            state.store.get_tab(&tab_id).unwrap().model.as_deref(),
            Some("claude-opus-5-5[1m]")
        );

        // Valid update and blank reset succeed on PATCH /api/tabs/{id}.
        let update_body = serde_json::to_vec(&json!({
            "model": "us.anthropic.claude-sonnet-4-6-v1:0",
        }))
        .unwrap();
        let update_resp = patch_tab(
            State(state.clone()),
            headers.clone(),
            AxumPath(tab_id.clone()),
            update_body.into(),
        )
        .await;
        assert_eq!(update_resp.status(), StatusCode::OK);
        assert_eq!(
            state.store.get_tab(&tab_id).unwrap().model.as_deref(),
            Some("us.anthropic.claude-sonnet-4-6-v1:0")
        );

        let clear_body = serde_json::to_vec(&json!({ "model": "   " })).unwrap();
        let clear_resp = patch_tab(
            State(state.clone()),
            headers,
            AxumPath(tab_id.clone()),
            clear_body.into(),
        )
        .await;
        assert_eq!(clear_resp.status(), StatusCode::OK);
        assert_eq!(state.store.get_tab(&tab_id).unwrap().model, None);

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn save_debug_dump_adds_collision_free_suffix_and_refuses_symlinks() {
        use std::os::unix::fs::PermissionsExt;

        let base = std::env::temp_dir().join(format!(
            "agentsterm-dump-sec-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&base).unwrap();
        let dumps_root = base.join("debug-dumps");

        let payload = DebugDumpUploadRequest {
            dump_id: Some("same-id".to_string()),
            created_at: Some(1_700_000_000_000),
            note: Some("first".to_string()),
            app_version: Some("1.0".to_string()),
            device_info: None,
            connection_summary: None,
            workspace_state_json: None,
            events_ndjson: Some("{\"ev\":1}\n".to_string()),
            logcat: None,
            last_crash: None,
            screenshot_png_base64: None,
        };
        let first = save_debug_dump_in(&dumps_root, &payload);
        let second = save_debug_dump_in(&dumps_root, &payload);
        assert!(first.ok);
        assert!(second.ok);
        assert_ne!(
            first.remote_dir, second.remote_dir,
            "uploads with identical timestamp and dump_id must not collide"
        );
        let dir_mode = fs::symlink_metadata(&first.remote_dir)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(dir_mode, 0o700);
        let meta_mode = fs::symlink_metadata(Path::new(&first.remote_dir).join("meta.json"))
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(meta_mode, 0o600);

        // Symlinked debug-dumps root is rejected without writing into target.
        let victim_dir = base.join("victim");
        fs::create_dir(&victim_dir).unwrap();
        let sym_root = base.join("sym-dumps");
        std::os::unix::fs::symlink(&victim_dir, &sym_root).unwrap();
        let refused = save_debug_dump_in(&sym_root, &payload);
        assert!(!refused.ok);
        assert_eq!(fs::read_dir(&victim_dir).unwrap().count(), 0);

        // Dot segments are never returned by sanitize_dump_segment.
        assert_ne!(sanitize_dump_segment(Some("..")), "..");
        assert_ne!(sanitize_dump_segment(Some(".")), ".");

        let _ = fs::remove_dir_all(&base);
    }
}
