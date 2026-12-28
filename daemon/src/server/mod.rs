//! HTTP and WebSocket server: shared `AppState`, the router, request logging, event broadcast and
//! daemon startup and shutdown. REST handlers are in `routes/`, sockets in `ws.rs`, `pty_ws.rs`
//! and `desktop_ws.rs`.

pub(crate) mod auth;
mod compression;
pub(crate) mod debug_dumps;
mod desktop_ws;
mod fs;
mod health;
mod info;
mod pty_ws;
mod routes;
mod tcp;
mod ws;

use axum::extract::{DefaultBodyLimit, MatchedPath, Request};
use axum::http::header::{HeaderName, HeaderValue};
use axum::middleware::Next;
use axum::response::Response;
use axum::routing::{delete, get, patch, post};
use axum::Router;
use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};
use tokio::net::TcpListener;
use tokio::sync::{mpsc, Notify};

use crate::content::artifacts::list_artifacts_async;
use crate::desktop::DesktopManager;
use crate::harnesses::models::warm_agent_models_cache;
use crate::phone_bridge::PhoneBridge;
use crate::protocol::{HtmlArtifact, WsServerEvent};
use crate::pty::PtyManager;
use crate::reminders::ReminderStore;
use crate::runner::{AgentRunner, BroadcastFn};
use crate::store::StateStore;
use crate::sys::config::{daemon_commit, ensure_debugging_docs, SERVER_VERSION};
use crate::sys::log::{
    generate_request_id, is_valid_request_id, log_fields, log_info, log_warn, LogLevel, LogValue,
};
use crate::sys::security_checks::is_safe_tab_id_bytes;
use crate::sys::trace::{self, TRACE_ROUTE};
use crate::sys::util::{lock_or_recover, now_ms};
use crate::update::{confirm_daemon_healthy, RestartPlan, UpdateManager};

pub(crate) use auth::token_digest;
#[cfg(any(test, feature = "fuzzing"))]
pub(crate) use auth::{
    check_browser_origin_headers, is_authorized_request, is_json_content_type,
    reject_non_json_content_type,
};
use auth::{reject_browser_origin, require_bearer_auth};

#[cfg(any(test, feature = "fuzzing"))]
pub(crate) use compression::{accepts_gzip, gunzip_bounded, parse_request_encoding};
use compression::{compress_and_decompress, route_max_body_bytes};
#[cfg(any(test, feature = "fuzzing"))]
pub(crate) use debug_dumps::sanitize_dump_segment;
#[cfg(test)]
pub(crate) use debug_dumps::save_debug_dump_in;

use desktop_ws::desktop_ws_handler;
use health::{spawn_host_health_sampler, HostHealthMonitor};
use info::{build_server_info, build_server_info_with_probes, ServerInfoProbeCache};
use pty_ws::pty_ws_handler;
use routes::{
    delete_daemon_update, delete_debug_trace, delete_reminder, delete_reminder_media, delete_tab,
    delete_tab_note, delete_tab_queue_item, get_app_status, get_closed_tabs, get_daemon_update,
    get_desktop, get_dumps, get_fs, get_info, get_models, get_reminder, get_reminder_media,
    get_reminders, get_reminders_upcoming, get_system_health, get_tab_artifact,
    get_tab_artifact_content, get_tab_artifacts, get_tab_attachment, get_tab_image,
    get_tab_message_tool_call, get_tab_messages, get_tabs, get_usage, not_found, patch_reminder,
    patch_tab, patch_tab_message, patch_tab_queue_item, post_agent_install, post_app_command,
    post_daemon_rollback, post_daemon_update, post_debug_trace, post_desktop_start,
    post_desktop_stop, post_dumps, post_reminder_ack, post_reminder_ack_handoff,
    post_reminder_media_artifact, post_reminder_media_image, post_reminders,
    post_reminders_conflicts, post_revive_closed_tab, post_tab_artifact,
    post_tab_artifact_publish_gist, post_tab_attachment, post_tab_interrupt, post_tab_message_edit,
    post_tab_messages, post_tab_notes, post_tab_read, post_tab_sign_in, post_tab_stdin, post_tabs,
    put_reminder_media, put_tab_artifact,
};
use ws::ws_handler;

pub(super) const PING_INTERVAL: Duration = Duration::from_secs(60);
const MIN_WS_PING_INTERVAL_MS: u64 = 50;
const MAX_WS_PING_INTERVAL_MS: u64 = 300_000;

pub(super) fn ws_ping_interval() -> Duration {
    std::env::var("AGENTSTERM_WS_PING_INTERVAL_MS")
        .ok()
        .and_then(|raw| raw.trim().parse::<u64>().ok())
        .map(|ms| Duration::from_millis(ms.clamp(MIN_WS_PING_INTERVAL_MS, MAX_WS_PING_INTERVAL_MS)))
        .unwrap_or(PING_INTERVAL)
}
/// How often the counters are sampled while a trace is being recorded.
const TRACE_SAMPLE_INTERVAL: Duration = Duration::from_millis(250);
pub(super) const WS_CLIENT_QUEUE_CAPACITY: usize = 256;
/// Max inbound message/frame size on `/ws` (must fit base64 screenshots & 512 KiB video chunks).
pub(super) const WS_MAX_MESSAGE_BYTES: usize = 16 * 1024 * 1024;
/// Max inbound message/frame size on `/api/tabs/:id/pty` (raw keystrokes, pastes, control JSON).
pub(super) const PTY_WS_MAX_MESSAGE_BYTES: usize = 256 * 1024;
pub(super) const PTY_WS_WRITE_TIMEOUT: Duration = Duration::from_secs(15);
pub(super) const MAX_DEBUG_DUMP_BODY: usize = 10 * 1024 * 1024;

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

pub(super) struct WsClientHandle {
    pub(super) tx: mpsc::Sender<String>,
    pub(super) subscribed_tab_id: Option<String>,
    pub(super) subscribed_host_health: bool,
    evicted: Arc<AtomicBool>,
    disconnect: Arc<Notify>,
}

enum WsBroadcastTarget<'a> {
    All,
    Tab(&'a str),
    HostHealth,
}

/// Shared state of the daemon's HTTP/WebSocket server, handed to every axum handler.
///
/// "App" means the axum application here, not the Android app: commands to the connected phone go
/// through the `phone_bridge` field ([`PhoneBridge`]).
pub(super) struct AppState {
    host: String,
    pub(super) token_hash: Option<[u8; 32]>,
    pub(super) store: StateStore,
    pub(super) reminders: ReminderStore,
    phone_bridge: PhoneBridge,
    pub(super) runner: AgentRunner,
    pty: PtyManager,
    pub(super) desktop: DesktopManager,
    pub(super) host_health: HostHealthMonitor,
    pub(super) update_manager: Arc<UpdateManager>,
    pub(super) info_probe_cache: Arc<ServerInfoProbeCache>,
    artifacts_cache: TabArtifactsCache,
    pub(super) ws_shutdown: tokio::sync::watch::Receiver<bool>,
    pub(super) ws_clients: Mutex<HashMap<u64, WsClientHandle>>,
}

impl AppState {
    pub(super) fn clear_tab_subscriptions(&self, tab_id: &str) {
        let mut clients = lock_or_recover(&self.ws_clients);
        for client in clients.values_mut() {
            if client.subscribed_tab_id.as_deref() == Some(tab_id) {
                client.subscribed_tab_id = None;
            }
        }
    }

    pub(super) fn has_host_health_subscribers(&self) -> bool {
        lock_or_recover(&self.ws_clients)
            .values()
            .any(|c| c.subscribed_host_health)
    }

    fn broadcast_raw_filtered(&self, raw: String, target: WsBroadcastTarget<'_>) {
        let mut span = trace::span("ws.broadcast");
        span.arg_int("bytes", raw.len() as i64);
        let mut dropped = Vec::new();
        {
            let mut clients = lock_or_recover(&self.ws_clients);
            span.arg_int("clients", clients.len() as i64);
            clients.retain(|id, client| {
                let matches = match target {
                    WsBroadcastTarget::All => true,
                    WsBroadcastTarget::Tab(tab_id) => {
                        client.subscribed_tab_id.as_deref() == Some(tab_id)
                    }
                    WsBroadcastTarget::HostHealth => client.subscribed_host_health,
                };
                if !matches {
                    return true;
                }
                match client.tx.try_send(raw.clone()) {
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
                }
            });
        }
        for id in dropped {
            self.phone_bridge.remove_socket(id);
        }
    }

    pub(super) fn broadcast_event(&self, event: &WsServerEvent) {
        let target = if let Some(tab_id) = event.subscribed_tab_filter() {
            // Skip JSON serialization entirely when no connected client is viewing this tab.
            let has_subscriber = lock_or_recover(&self.ws_clients)
                .values()
                .any(|c| c.subscribed_tab_id.as_deref() == Some(tab_id));
            if !has_subscriber {
                return;
            }
            WsBroadcastTarget::Tab(tab_id)
        } else if matches!(event, WsServerEvent::HostHealth { .. }) {
            if !self.has_host_health_subscribers() {
                return;
            }
            WsBroadcastTarget::HostHealth
        } else {
            WsBroadcastTarget::All
        };
        if let Ok(raw) = serde_json::to_string(event) {
            self.broadcast_raw_filtered(raw, target);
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

    async fn server_info_refreshed(&self) -> crate::protocol::ServerInfo {
        let host = self.host.clone();
        let cache = Arc::clone(&self.info_probe_cache);
        tokio::task::spawn_blocking(move || {
            let probes = cache.refresh_agent_binaries();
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
        let loaded = list_artifacts_async(tab_id.to_string()).await;
        self.artifacts_cache
            .insert_if_current(tab_id.to_string(), expected_gen, loaded.clone());
        loaded
    }
}

/// HTTP header carrying the phone <-> daemon correlation ID.
pub(in crate::server) const REQUEST_ID_HEADER: &str = "x-request-id";
const SLOW_REQUEST_WARN_MS: u64 = 5_000;

/// Per-request correlation ID attached to Axum request extensions by `observe_http_request`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(in crate::server) struct RequestId(pub String);

fn resolve_request_id(req: &Request) -> String {
    req.headers()
        .get(REQUEST_ID_HEADER)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| is_valid_request_id(s))
        .map_or_else(generate_request_id, ToOwned::to_owned)
}

fn extract_validated_tab_id(route: &str, path: &str) -> Option<String> {
    let raw = if route.starts_with("/api/tabs/closed/{id}") {
        path.strip_prefix("/api/tabs/closed/")?.split('/').next()?
    } else if route.starts_with("/api/tabs/{id}") {
        path.strip_prefix("/api/tabs/")?.split('/').next()?
    } else {
        return None;
    };
    is_safe_tab_id_bytes(raw.as_bytes()).then(|| raw.to_string())
}

fn http_log_level(method: &str, status: u16, latency_ms: u64) -> LogLevel {
    if status >= 500 || latency_ms >= SLOW_REQUEST_WARN_MS {
        LogLevel::Warn
    } else if status >= 400 || status == 101 || method != "GET" {
        LogLevel::Info
    } else {
        LogLevel::Debug
    }
}

/// Propagates/echoes `X-Request-Id`, records Perfetto HTTP spans (using route templates and
/// validated correlation IDs, never user content), and emits structured logfmt access logs.
async fn observe_http_request(mut req: Request, next: Next) -> Response {
    let req_id = resolve_request_id(&req);
    req.extensions_mut().insert(RequestId(req_id.clone()));

    let method = req.method().as_str().to_string();
    let route = req
        .extensions()
        .get::<MatchedPath>()
        .map_or("unmatched", MatchedPath::as_str)
        .to_string();
    let tab_id = extract_validated_tab_id(&route, req.uri().path());
    let started = Instant::now();

    // Perfetto spans carry only the route template and ephemeral `req_id` (never `tab_id` or
    // user content); structured daemon logs below carry `tab_id` alongside `req_id`.
    let mut span = if trace::enabled() && route != TRACE_ROUTE {
        trace::async_span_with_str_args(
            "http",
            format!("{method} {route}"),
            &[("req_id", req_id.as_str())],
        )
    } else {
        trace::async_span("http", "")
    };

    let mut response = next.run(req).await;
    let status = response.status().as_u16();
    let latency_ms = started.elapsed().as_millis() as u64;

    if let Ok(header_val) = HeaderValue::from_str(&req_id) {
        response
            .headers_mut()
            .insert(HeaderName::from_static(REQUEST_ID_HEADER), header_val);
    }

    span.arg_int("status", i64::from(status));
    span.arg_int("latency_ms", latency_ms as i64);

    if route != TRACE_ROUTE {
        let lvl = http_log_level(&method, status, latency_ms);
        if let Some(ref tid) = tab_id {
            log_fields(
                lvl,
                "HTTP request",
                &[
                    ("req_id", LogValue::from(req_id.as_str())),
                    ("method", LogValue::from(method.as_str())),
                    ("route", LogValue::from(route.as_str())),
                    ("tab_id", LogValue::from(tid.as_str())),
                    ("status", LogValue::from(status)),
                    ("latency_ms", LogValue::from(latency_ms)),
                ],
            );
        } else {
            log_fields(
                lvl,
                "HTTP request",
                &[
                    ("req_id", LogValue::from(req_id.as_str())),
                    ("method", LogValue::from(method.as_str())),
                    ("route", LogValue::from(route.as_str())),
                    ("status", LogValue::from(status)),
                    ("latency_ms", LogValue::from(latency_ms)),
                ],
            );
        }
    }
    response
}

fn page_size_bytes() -> i64 {
    static PAGE_SIZE: OnceLock<i64> = OnceLock::new();
    *PAGE_SIZE.get_or_init(|| {
        // SAFETY: sysconf has no preconditions.
        unsafe { libc::sysconf(libc::_SC_PAGESIZE) }
    })
}

pub(crate) async fn resident_memory_bytes_async() -> Option<i64> {
    let statm = tokio::fs::read_to_string("/proc/self/statm").await.ok()?;
    let pages: i64 = statm.split_whitespace().nth(1)?.parse().ok()?;
    Some(pages * page_size_bytes())
}

impl AppState {
    async fn sample_trace_counters(&self) {
        if let Some(bytes) = resident_memory_bytes_async().await {
            trace::counter("memory.rss_bytes", bytes);
        }
        trace::counter("ws.clients", lock_or_recover(&self.ws_clients).len() as i64);
        trace::counter("turns.active", self.runner.active_turn_count() as i64);
        trace::counter("tabs.open", self.store.open_tab_count() as i64);
        trace::counter("desktop.viewers", self.desktop.viewer_count() as i64);
    }
}

/// Samples the counters until the recording that was running when it was called ends.
pub(super) fn spawn_trace_sampler(st: Arc<AppState>) {
    let Some(recording) = trace::recording_id() else {
        return;
    };
    tokio::spawn(async move {
        while trace::recording_id() == Some(recording) {
            st.sample_trace_counters().await;
            tokio::time::sleep(TRACE_SAMPLE_INTERVAL).await;
        }
    });
}

pub(super) async fn start_trace_async(
    dir: PathBuf,
) -> Result<Result<PathBuf, trace::StartError>, tokio::task::JoinError> {
    tokio::task::spawn_blocking(move || trace::start(&dir)).await
}

pub(super) async fn stop_trace_async() -> Result<Option<trace::Summary>, tokio::task::JoinError> {
    tokio::task::spawn_blocking(trace::stop).await
}

#[allow(clippy::too_many_lines)] // Top-level HTTP/WS route table registration.
fn build_router(state: Arc<AppState>) -> Router {
    Router::new()
        .route("/ws", get(ws_handler))
        .route("/api/info", get(get_info))
        .route("/api/system/health", get(get_system_health))
        .route(
            "/api/daemon/update",
            get(get_daemon_update)
                .post(post_daemon_update)
                .delete(delete_daemon_update),
        )
        .route("/api/daemon/rollback", post(post_daemon_rollback))
        .route("/api/agents/{agent}/models", get(get_models))
        .route("/api/agents/{agent}/usage", get(get_usage))
        .route("/api/agents/{agent}/install", post(post_agent_install))
        .route("/api/fs", get(get_fs))
        .route(
            "/api/debug/dumps",
            get(get_dumps)
                .post(post_dumps)
                .layer(DefaultBodyLimit::max(route_max_body_bytes(
                    "/api/debug/dumps",
                ))),
        )
        .route(
            TRACE_ROUTE,
            post(post_debug_trace).delete(delete_debug_trace),
        )
        .route("/api/app/status", get(get_app_status))
        .route(
            "/api/app/command",
            // `artifact_preview` carries a whole HTML artifact in its arguments.
            post(post_app_command).layer(DefaultBodyLimit::max(route_max_body_bytes(
                "/api/app/command",
            ))),
        )
        .route("/api/desktop", get(get_desktop))
        .route("/api/desktop/start", post(post_desktop_start))
        .route("/api/desktop/stop", post(post_desktop_stop))
        .route("/api/desktop/stream", get(desktop_ws_handler))
        .route("/api/tabs", get(get_tabs).post(post_tabs))
        .route("/api/tabs/closed", get(get_closed_tabs))
        .route("/api/tabs/closed/{id}/revive", post(post_revive_closed_tab))
        .route("/api/tabs/{id}", patch(patch_tab).delete(delete_tab))
        .route(
            "/api/tabs/{id}/messages",
            get(get_tab_messages).post(post_tab_messages),
        )
        .route(
            "/api/tabs/{id}/messages/{message}",
            patch(patch_tab_message),
        )
        .route(
            "/api/tabs/{id}/messages/{message}/edit",
            post(post_tab_message_edit),
        )
        .route(
            "/api/tabs/{id}/messages/{message}/tools/{tool}",
            get(get_tab_message_tool_call),
        )
        .route(
            "/api/tabs/{id}/attachments",
            // The limit sits just above the cap so an oversized image gets the JSON error.
            post(post_tab_attachment).layer(DefaultBodyLimit::max(route_max_body_bytes(
                "/api/tabs/{id}/attachments",
            ))),
        )
        .route(
            "/api/tabs/{id}/attachments/{attachment}",
            get(get_tab_attachment),
        )
        .route("/api/tabs/{id}/image", get(get_tab_image))
        .route(
            "/api/tabs/{id}/artifacts",
            get(get_tab_artifacts)
                .post(post_tab_artifact)
                .layer(DefaultBodyLimit::max(route_max_body_bytes(
                    "/api/tabs/{id}/artifacts",
                ))),
        )
        .route(
            "/api/tabs/{id}/artifacts/{artifact}",
            get(get_tab_artifact)
                .put(put_tab_artifact)
                .layer(DefaultBodyLimit::max(route_max_body_bytes(
                    "/api/tabs/{id}/artifacts/{artifact}",
                ))),
        )
        .route(
            "/api/tabs/{id}/artifacts/{artifact}/content",
            get(get_tab_artifact_content),
        )
        .route(
            "/api/tabs/{id}/artifacts/{artifact}/publish-gist",
            post(post_tab_artifact_publish_gist),
        )
        .route(
            "/api/tabs/{id}/queue/{item}",
            patch(patch_tab_queue_item).delete(delete_tab_queue_item),
        )
        .route("/api/tabs/{id}/interrupt", post(post_tab_interrupt))
        .route("/api/tabs/{id}/sign-in", post(post_tab_sign_in))
        .route("/api/tabs/{id}/stdin", post(post_tab_stdin))
        .route("/api/tabs/{id}/pty", get(pty_ws_handler))
        .route("/api/tabs/{id}/read", post(post_tab_read))
        .route("/api/tabs/{id}/notes", post(post_tab_notes))
        .route("/api/tabs/{id}/notes/{note}", delete(delete_tab_note))
        .route("/api/reminders", get(get_reminders).post(post_reminders))
        .route("/api/reminders/upcoming", get(get_reminders_upcoming))
        .route("/api/reminders/conflicts", post(post_reminders_conflicts))
        .route(
            "/api/reminders/{id}",
            get(get_reminder)
                .patch(patch_reminder)
                .delete(delete_reminder),
        )
        .route("/api/reminders/{id}/ack", post(post_reminder_ack))
        .route(
            "/api/reminders/{id}/ack-handoff",
            post(post_reminder_ack_handoff),
        )
        .route(
            "/api/reminders/{id}/media/image",
            // The limit sits just above the cap so an oversized image gets the JSON error.
            post(post_reminder_media_image).layer(DefaultBodyLimit::max(route_max_body_bytes(
                "/api/reminders/{id}/media/image",
            ))),
        )
        .route(
            "/api/reminders/{id}/media/artifact",
            post(post_reminder_media_artifact).layer(DefaultBodyLimit::max(route_max_body_bytes(
                "/api/reminders/{id}/media/artifact",
            ))),
        )
        .route(
            "/api/reminders/{id}/media/{media}",
            get(get_reminder_media)
                .put(put_reminder_media)
                .delete(delete_reminder_media)
                .layer(DefaultBodyLimit::max(route_max_body_bytes(
                    "/api/reminders/{id}/media/{media}",
                ))),
        )
        .route_layer(axum::middleware::from_fn(compress_and_decompress))
        .route_layer(axum::middleware::from_fn_with_state(
            state.clone(),
            require_bearer_auth,
        ))
        .fallback(not_found)
        .layer(axum::middleware::from_fn(reject_browser_origin))
        .layer(axum::middleware::from_fn(observe_http_request))
        .with_state(state)
}

#[allow(clippy::too_many_lines)] // Top-level daemon server bootstrap, router assembly, and graceful shutdown.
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
    let reminders = ReminderStore::load(&store.open_tab_ids());
    let phone_bridge = PhoneBridge::new();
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
        let runner = AgentRunner::new(store.clone(), Arc::clone(&broadcast))
            .with_reminders(reminders.clone());
        let desktop_broadcast = Arc::clone(&broadcast);
        let desktop = DesktopManager::new(Arc::new(move |status| {
            desktop_broadcast(WsServerEvent::DesktopStatus {
                desktop: status,
                ts: now_ms(),
            });
        }));
        #[allow(clippy::expect_used)] // Single-shot startup cell populated directly above.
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
            reminders: reminders.clone(),
            phone_bridge: phone_bridge.clone(),
            runner,
            pty: PtyManager::new(),
            desktop,
            host_health: HostHealthMonitor::new(),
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
    spawn_host_health_sampler(state.clone());
    // Looks for a display server in the background so that the first snapshot can already say
    // whether the desktop is available.
    let desktop_probe = state.desktop.clone();
    tokio::spawn(async move {
        desktop_probe.refreshed_status().await;
    });
    let app = build_router(state.clone());

    let bind_addr = crate::sys::config::format_host_port(&host, port);
    let addr: SocketAddr = bind_addr
        .parse()
        .map_err(|e| format!("Invalid bind address {bind_addr}: {e}"))?;
    let listener = TcpListener::bind(addr)
        .await
        .map_err(|e| format!("Failed to bind {bind_addr}: {e}"))?;

    // Confirm any pending self-update now that StateStore + TcpListener are healthy.
    confirm_daemon_healthy();

    let commit = daemon_commit();
    let short_commit = crate::sys::util::short_hash(&commit);
    log_info(&format!(
        "AgentsTerm daemon v{SERVER_VERSION} (rust, commit {short_commit}, pid {}) listening on http://{bind_addr} (auth=bearer)",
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
        state_shutdown.pty.shutdown_all().await;
        state_shutdown.desktop.shutdown().await;
        if let Err(err) = state_shutdown.store.save_now_async().await {
            log_warn(&format!("Shutdown store flush failed: {err}"));
        }
    };

    axum::serve(tcp::tune_listener(listener), app)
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
    if let Ok(Some(summary)) = stop_trace_async().await {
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
mod tests;
