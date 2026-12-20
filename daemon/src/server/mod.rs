pub(crate) mod auth;
pub(crate) mod debug_dumps;
mod desktop_ws;
mod fs;
mod health;
mod info;
mod pty_ws;
mod routes;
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

use crate::app_state::AppStateBroker;
use crate::content::artifacts::{list_artifacts_async, MAX_ARTIFACT_REQUEST_BODY};
use crate::content::attachments::MAX_ATTACHMENT_BYTES;
use crate::desktop::DesktopManager;
use crate::harnesses::models::warm_agent_models_cache;
use crate::protocol::{HtmlArtifact, WsServerEvent};
use crate::pty::PtyManager;
use crate::reminders::{ReminderStore, MAX_NOTE_HTML_REQUEST_BODY, MAX_NOTE_IMAGE_BYTES};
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
    patch_tab, patch_tab_message, patch_tab_queue_item, post_app_command, post_daemon_rollback,
    post_daemon_update, post_debug_trace, post_desktop_start, post_desktop_stop, post_dumps,
    post_reminder_ack, post_reminder_ack_handoff, post_reminder_media_artifact,
    post_reminder_media_image, post_reminders, post_reminders_conflicts, post_revive_closed_tab,
    post_tab_artifact, post_tab_artifact_publish_gist, post_tab_attachment, post_tab_interrupt,
    post_tab_message_edit, post_tab_messages, post_tab_notes, post_tab_read, post_tab_sign_in,
    post_tab_stdin, post_tabs, put_reminder_media, put_tab_artifact,
};
use ws::ws_handler;

pub(super) const PING_INTERVAL: Duration = Duration::from_secs(25);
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
const MAX_DEBUG_DUMP_BODY: usize = 10 * 1024 * 1024;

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

pub(super) struct AppState {
    host: String,
    pub(super) token_hash: Option<[u8; 32]>,
    pub(super) store: StateStore,
    pub(super) reminders: ReminderStore,
    app_state: AppStateBroker,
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
            self.app_state.remove_socket(id);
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
            post(post_tab_attachment).layer(DefaultBodyLimit::max(MAX_ATTACHMENT_BYTES + 1)),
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
            post(post_reminder_media_image).layer(DefaultBodyLimit::max(MAX_NOTE_IMAGE_BYTES + 1)),
        )
        .route(
            "/api/reminders/{id}/media/artifact",
            post(post_reminder_media_artifact)
                .layer(DefaultBodyLimit::max(MAX_NOTE_HTML_REQUEST_BODY)),
        )
        .route(
            "/api/reminders/{id}/media/{media}",
            get(get_reminder_media)
                .put(put_reminder_media)
                .delete(delete_reminder_media)
                .layer(DefaultBodyLimit::max(MAX_NOTE_IMAGE_BYTES + 1)),
        )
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
            app_state: app_state.clone(),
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
mod tests {
    use super::auth::*;
    use super::debug_dumps::prune_old_debug_dumps;
    use super::*;
    use crate::protocol::{CreateTabRequest, DebugDumpUploadRequest};
    use axum::extract::{Path as AxumPath, State};
    use axum::http::{HeaderMap, HeaderValue, StatusCode};
    use serde_json::json;
    use std::fs;
    use std::path::Path;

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

    use crate::sys::util::TempDirGuard;

    #[tokio::test]
    async fn broadcast_raw_evicts_slow_ws_subscriber_cleanly() {
        let tmp = TempDirGuard::new("agentsterm-ws-bound-test");
        let store = StateStore::open_in(tmp.0.clone());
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
            reminders: ReminderStore::load_in(
                tmp.0.join("reminders"),
                &std::collections::HashSet::new(),
            ),
            app_state: app_state.clone(),
            runner,
            pty: PtyManager::new(),
            desktop: DesktopManager::new(Arc::new(|_| {})),
            host_health: HostHealthMonitor::new(),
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
                subscribed_tab_id: None,
                subscribed_host_health: false,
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
                subscribed_tab_id: None,
                subscribed_host_health: false,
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
            state.broadcast_raw_filtered(format!(r#"{{"seq":{i}}}"#), WsBroadcastTarget::All);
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
    }

    #[test]
    fn prune_old_debug_dumps_keeps_newest_preserves_target_and_ignores_symlink() {
        let root = TempDirGuard::new("agentsterm-dump-prune");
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
        let tmp = TempDirGuard::new("agentsterm-model-val-test");
        let store = StateStore::open_in(tmp.0.clone());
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
            reminders: ReminderStore::load_in(
                tmp.0.join("reminders"),
                &std::collections::HashSet::new(),
            ),
            app_state,
            runner,
            pty: PtyManager::new(),
            desktop: DesktopManager::new(Arc::new(|_| {})),
            host_health: HostHealthMonitor::new(),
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
    }

    #[test]
    fn save_debug_dump_adds_collision_free_suffix_and_refuses_symlinks() {
        use std::os::unix::fs::PermissionsExt;

        let base = TempDirGuard::new("agentsterm-dump-sec");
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

    #[tokio::test]
    async fn post_tab_messages_and_interrupt_validate_and_deduplicate_client_mutation_id() {
        use axum::body::to_bytes;
        use axum::extract::{Path as AxumPath, State};
        use axum::http::HeaderValue;
        use serde_json::json;

        let tmp = TempDirGuard::new("agentsterm-mut-http-test");
        let store = StateStore::open_in(tmp.0.clone());
        let app_state = AppStateBroker::new();
        let (_ws_shutdown_tx, ws_shutdown_rx) = tokio::sync::watch::channel(false);
        let (restart_tx, _restart_rx) = tokio::sync::oneshot::channel();
        let noop_broadcast: BroadcastFn = Arc::new(|_| {});
        let runner = AgentRunner::new(store.clone(), noop_broadcast);
        let update_manager = UpdateManager::new(
            "127.0.0.1".to_string(),
            7599,
            None,
            runner.clone(),
            Arc::new(|_| {}),
            restart_tx,
        );
        let state = Arc::new(AppState {
            host: "127.0.0.1".to_string(),
            token_hash: token_digest("secret"),
            store: store.clone(),
            reminders: ReminderStore::load_in(
                tmp.0.join("reminders"),
                &std::collections::HashSet::new(),
            ),
            app_state,
            runner,
            pty: PtyManager::new(),
            desktop: DesktopManager::new(Arc::new(|_| {})),
            host_health: HostHealthMonitor::new(),
            update_manager,
            info_probe_cache: Arc::new(ServerInfoProbeCache::default()),
            artifacts_cache: TabArtifactsCache::default(),
            ws_shutdown: ws_shutdown_rx,
            ws_clients: Mutex::new(HashMap::new()),
        });

        let mut headers = HeaderMap::new();
        headers.insert("authorization", HeaderValue::from_static("Bearer secret"));
        headers.insert("content-type", HeaderValue::from_static("application/json"));

        let tab = store
            .create_tab(
                "claude",
                None,
                Some(&tmp.to_string_lossy()),
                None,
                Some("sonnet"),
                None,
                None,
            )
            .unwrap();

        // Invalid clientMutationId (too long or control/space chars) returns 400 on both routes.
        let too_long = "a".repeat(129);
        for bad in [too_long.as_str(), "has space", "bad\nid", "bad/slash"] {
            let body = serde_json::to_vec(&json!({
                "text": "/model opus",
                "clientMutationId": bad,
            }))
            .unwrap();
            let resp = post_tab_messages(
                State(state.clone()),
                None,
                headers.clone(),
                AxumPath(tab.id.clone()),
                body.into(),
            )
            .await;
            assert_eq!(
                resp.status(),
                StatusCode::BAD_REQUEST,
                "messages bad={bad:?}"
            );

            let int_body = serde_json::to_vec(&json!({
                "processQueue": true,
                "text": "hi",
                "clientMutationId": bad,
            }))
            .unwrap();
            let int_resp = post_tab_interrupt(
                State(state.clone()),
                headers.clone(),
                AxumPath(tab.id.clone()),
                int_body.into(),
            )
            .await;
            assert_eq!(
                int_resp.status(),
                StatusCode::BAD_REQUEST,
                "interrupt bad={bad:?}"
            );
        }

        // Validation failure (empty text) must NOT cache clientMutationId.
        let empty_body = serde_json::to_vec(&json!({
            "text": "   ",
            "clientMutationId": "mut-http-1",
        }))
        .unwrap();
        let empty_resp = post_tab_messages(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath(tab.id.clone()),
            empty_body.into(),
        )
        .await;
        assert_eq!(empty_resp.status(), StatusCode::BAD_REQUEST);
        assert!(store.lookup_mutation(&tab.id, "mut-http-1").is_none());

        // Subsequent valid send with the same ID succeeds and echoes clientMutationId.
        let ok_body = serde_json::to_vec(&json!({
            "text": "/model opus",
            "clientMutationId": "mut-http-1",
        }))
        .unwrap();
        let resp1 = post_tab_messages(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath(tab.id.clone()),
            ok_body.clone().into(),
        )
        .await;
        assert_eq!(resp1.status(), StatusCode::OK);
        let bytes1 = to_bytes(resp1.into_body(), 1024 * 1024).await.unwrap();
        let parsed1: crate::protocol::SendMessageResponse =
            serde_json::from_slice(&bytes1).unwrap();

        // Duplicate retry returns the exact same userMessage & assistantMessage.
        let resp2 = post_tab_messages(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath(tab.id.clone()),
            ok_body.into(),
        )
        .await;
        assert_eq!(resp2.status(), StatusCode::OK);
        let bytes2 = to_bytes(resp2.into_body(), 1024 * 1024).await.unwrap();
        let parsed2: crate::protocol::SendMessageResponse =
            serde_json::from_slice(&bytes2).unwrap();
        assert_eq!(parsed1, parsed2);
        assert_eq!(store.get_messages(&tab.id).len(), 2);

        // Retrying POST /interrupt with an already-dispatched clientMutationId returns 200 OK
        // without failing on missing attachments or re-enqueueing.
        let int_retry = serde_json::to_vec(&json!({
            "processQueue": true,
            "text": "/model opus",
            "attachments": ["att_missing_after_cleanup"],
            "clientMutationId": "mut-http-1",
        }))
        .unwrap();
        let int_resp = post_tab_interrupt(
            State(state.clone()),
            headers,
            AxumPath(tab.id.clone()),
            int_retry.into(),
        )
        .await;
        assert_eq!(int_resp.status(), StatusCode::OK);
        assert!(store.get_tab(&tab.id).unwrap().queued_messages.is_empty());
    }

    #[tokio::test]
    async fn post_tab_message_edit_validates_truncates_broadcasts_and_deduplicates() {
        use axum::body::to_bytes;
        use axum::extract::{Path as AxumPath, State};
        use axum::http::{HeaderMap, HeaderValue, StatusCode};
        use serde_json::json;
        use std::sync::Mutex;

        let tmp = TempDirGuard::new("agentsterm-edit-msg-http-test");
        let store = StateStore::open_in(tmp.0.clone());
        let app_state = AppStateBroker::new();
        let (_ws_shutdown_tx, ws_shutdown_rx) = tokio::sync::watch::channel(false);
        let (restart_tx, _restart_rx) = tokio::sync::oneshot::channel();
        let events: Arc<Mutex<Vec<WsServerEvent>>> = Arc::new(Mutex::new(Vec::new()));
        let events_sink = Arc::clone(&events);
        let capture_broadcast: BroadcastFn = Arc::new(move |ev| {
            events_sink.lock().unwrap().push(ev);
        });
        let runner = AgentRunner::new(store.clone(), capture_broadcast);
        let update_manager = UpdateManager::new(
            "127.0.0.1".to_string(),
            0,
            None,
            runner.clone(),
            Arc::new(|_| {}),
            restart_tx,
        );
        let state = Arc::new(AppState {
            host: "127.0.0.1".to_string(),
            token_hash: None,
            store: store.clone(),
            reminders: ReminderStore::load_in(tmp.0.clone(), &std::collections::HashSet::new()),
            app_state,
            runner,
            pty: PtyManager::new(),
            desktop: DesktopManager::new(Arc::new(|_| {})),
            host_health: HostHealthMonitor::new(),
            update_manager,
            info_probe_cache: Arc::new(ServerInfoProbeCache::default()),
            artifacts_cache: TabArtifactsCache::default(),
            ws_shutdown: ws_shutdown_rx,
            ws_clients: Mutex::new(HashMap::new()),
        });

        let tab = store
            .create_tab("claude", None, None, None, None, None, None)
            .unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(
            axum::http::header::CONTENT_TYPE,
            HeaderValue::from_static("application/json"),
        );

        // Seed 2 turns (using `/model` commands so turns complete synchronously without spawning CLIs).
        let send1 = post_tab_messages(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath(tab.id.clone()),
            serde_json::to_vec(&json!({ "text": "/model sonnet" }))
                .unwrap()
                .into(),
        )
        .await;
        assert_eq!(send1.status(), StatusCode::OK);
        let parsed1: crate::protocol::SendMessageResponse =
            serde_json::from_slice(&to_bytes(send1.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        let (u1_id, a1_id) = match parsed1 {
            crate::protocol::SendMessageResponse::Immediate {
                user_message,
                assistant_message,
            } => (user_message.id, assistant_message.id),
            other => panic!("expected immediate response, got {other:?}"),
        };

        let send2 = post_tab_messages(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath(tab.id.clone()),
            serde_json::to_vec(&json!({ "text": "/model opus" }))
                .unwrap()
                .into(),
        )
        .await;
        assert_eq!(send2.status(), StatusCode::OK);
        let parsed2: crate::protocol::SendMessageResponse =
            serde_json::from_slice(&to_bytes(send2.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        let (u2_id, a2_id) = match parsed2 {
            crate::protocol::SendMessageResponse::Immediate {
                user_message,
                assistant_message,
            } => (user_message.id, assistant_message.id),
            other => panic!("expected immediate response, got {other:?}"),
        };

        // Reject editing assistant message (400) and empty body (400).
        let bad_role = post_tab_message_edit(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath((tab.id.clone(), a2_id.clone())),
            serde_json::to_vec(&json!({ "text": "/model haiku" }))
                .unwrap()
                .into(),
        )
        .await;
        assert_eq!(bad_role.status(), StatusCode::BAD_REQUEST);

        let empty_resp = post_tab_message_edit(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath((tab.id.clone(), u2_id.clone())),
            serde_json::to_vec(&json!({ "text": "   " }))
                .unwrap()
                .into(),
        )
        .await;
        assert_eq!(empty_resp.status(), StatusCode::BAD_REQUEST);

        // Reject replyTo pointing to a message at/after the edit point.
        let bad_reply = post_tab_message_edit(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath((tab.id.clone(), u2_id.clone())),
            serde_json::to_vec(&json!({
                "text": "/model haiku",
                "replyToMessageId": a2_id,
            }))
            .unwrap()
            .into(),
        )
        .await;
        assert_eq!(bad_reply.status(), StatusCode::BAD_REQUEST);

        events.lock().unwrap().clear();

        // Edit u2 with a valid replyTo referencing a1 and a clientMutationId.
        let edit_body = serde_json::to_vec(&json!({
            "text": "/model haiku",
            "replyToMessageId": a1_id,
            "clientMutationId": "mut-edit-1",
        }))
        .unwrap();
        let edit_resp = post_tab_message_edit(
            State(state.clone()),
            None,
            headers.clone(),
            AxumPath((tab.id.clone(), u2_id.clone())),
            edit_body.clone().into(),
        )
        .await;
        assert_eq!(edit_resp.status(), StatusCode::OK);
        let edit_parsed: crate::protocol::SendMessageResponse =
            serde_json::from_slice(&to_bytes(edit_resp.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();

        let msgs = store.get_messages(&tab.id);
        assert_eq!(msgs.len(), 4);
        assert_eq!(msgs[0].id, u1_id);
        assert_eq!(msgs[1].id, a1_id);
        assert_ne!(msgs[2].id, u2_id);
        assert_eq!(msgs[2].text, "/model haiku");
        assert_eq!(
            msgs[2].reply_to.as_ref().map(|r| r.message_id.as_str()),
            Some(a1_id.as_str())
        );

        // Verify WS events emitted MessagesTruncated strictly before the new MessageCreated events.
        let captured = events.lock().unwrap().clone();
        let trunc_pos = captured
            .iter()
            .position(|e| matches!(e, WsServerEvent::MessagesTruncated { from_message_id, remaining_count: 2, .. } if from_message_id == &u2_id))
            .expect("MessagesTruncated event must be emitted");
        let created_pos = captured
            .iter()
            .position(|e| matches!(e, WsServerEvent::MessageCreated { message, .. } if message.id == msgs[2].id))
            .expect("MessageCreated event for edited user message must be emitted");
        assert!(trunc_pos < created_pos);

        // Idempotent retry with the same clientMutationId returns the exact same response without re-truncating.
        let retry_resp = post_tab_message_edit(
            State(state.clone()),
            None,
            headers,
            AxumPath((tab.id.clone(), u2_id)),
            edit_body.into(),
        )
        .await;
        assert_eq!(retry_resp.status(), StatusCode::OK);
        let retry_parsed: crate::protocol::SendMessageResponse =
            serde_json::from_slice(&to_bytes(retry_resp.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        assert_eq!(edit_parsed, retry_parsed);
    }

    #[tokio::test]
    async fn observe_http_request_echoes_and_validates_request_id() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};

        let tmp = TempDirGuard::new("agentsterm-reqid-http-test");
        let store = StateStore::open_in(tmp.0.clone());
        let app_state = AppStateBroker::new();
        let (_ws_shutdown_tx, ws_shutdown_rx) = tokio::sync::watch::channel(false);
        let (restart_tx, _restart_rx) = tokio::sync::oneshot::channel();
        let noop_broadcast: BroadcastFn = Arc::new(|_| {});
        let runner = AgentRunner::new(store.clone(), noop_broadcast);
        let update_manager = UpdateManager::new(
            "127.0.0.1".to_string(),
            0,
            None,
            runner.clone(),
            Arc::new(|_| {}),
            restart_tx,
        );
        let state = Arc::new(AppState {
            host: "127.0.0.1".to_string(),
            token_hash: token_digest("test-token"),
            store,
            reminders: ReminderStore::load_in(
                tmp.0.join("reminders"),
                &std::collections::HashSet::new(),
            ),
            app_state,
            runner,
            pty: PtyManager::new(),
            desktop: DesktopManager::new(Arc::new(|_| {})),
            host_health: HostHealthMonitor::new(),
            update_manager,
            info_probe_cache: Arc::new(ServerInfoProbeCache::default()),
            artifacts_cache: TabArtifactsCache::default(),
            ws_shutdown: ws_shutdown_rx,
            ws_clients: Mutex::new(HashMap::new()),
        });
        let app = build_router(state);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });

        async fn send_raw(addr: SocketAddr, req_id_header: Option<&str>) -> String {
            let mut stream = tokio::net::TcpStream::connect(addr).await.unwrap();
            let mut raw = format!(
                "GET /api/info HTTP/1.1\r\nHost: {addr}\r\nAuthorization: Bearer test-token\r\nConnection: close\r\n"
            );
            if let Some(val) = req_id_header {
                raw.push_str(&format!("X-Request-Id: {val}\r\n"));
            }
            raw.push_str("\r\n");
            stream.write_all(raw.as_bytes()).await.unwrap();
            let mut resp = String::new();
            stream.read_to_string(&mut resp).await.unwrap();
            resp
        }

        fn header_value(resp: &str, name: &str) -> Option<String> {
            let target = name.to_ascii_lowercase();
            resp.split("\r\n\r\n")
                .next()?
                .lines()
                .skip(1)
                .find_map(|line| {
                    let (k, v) = line.split_once(':')?;
                    if k.trim().eq_ignore_ascii_case(&target) {
                        Some(v.trim().to_string())
                    } else {
                        None
                    }
                })
        }

        // 1. Valid client X-Request-Id is preserved and echoed back.
        let resp_valid = send_raw(addr, Some("req_client123456")).await;
        assert!(resp_valid.starts_with("HTTP/1.1 200"));
        assert_eq!(
            header_value(&resp_valid, REQUEST_ID_HEADER).as_deref(),
            Some("req_client123456")
        );

        // 2. Missing X-Request-Id generates a valid daemon req_* ID.
        let resp_missing = send_raw(addr, None).await;
        assert!(resp_missing.starts_with("HTTP/1.1 200"));
        let generated = header_value(&resp_missing, REQUEST_ID_HEADER).unwrap_or_default();
        assert!(generated.starts_with("req_"), "got {generated:?}");
        assert!(is_valid_request_id(&generated));

        // 3. Invalid X-Request-Id (spaces) is replaced with a fresh daemon ID.
        let resp_bad = send_raw(addr, Some("bad id with spaces")).await;
        assert!(resp_bad.starts_with("HTTP/1.1 200"));
        let sanitized = header_value(&resp_bad, REQUEST_ID_HEADER).unwrap_or_default();
        assert_ne!(sanitized, "bad id with spaces");
        assert!(sanitized.starts_with("req_"));

        server.abort();

        // 4. Route tab_id extraction only accepts safe tab IDs.
        assert_eq!(
            extract_validated_tab_id("/api/tabs/{id}/messages", "/api/tabs/tab_42/messages"),
            Some("tab_42".to_string())
        );
        assert_eq!(
            extract_validated_tab_id(
                "/api/tabs/closed/{id}/revive",
                "/api/tabs/closed/tab_9/revive"
            ),
            Some("tab_9".to_string())
        );
        assert_eq!(
            extract_validated_tab_id("/api/tabs/{id}/messages", "/api/tabs/../etc/messages"),
            None
        );
        assert_eq!(extract_validated_tab_id("/api/info", "/api/info"), None);
    }

    #[tokio::test]
    async fn bearer_auth_origin_and_required_json_middleware_enforce_guards() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};

        let tmp = TempDirGuard::new("agentsterm-auth-mw-test");
        let store = StateStore::open_in(tmp.0.clone());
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
            reminders: ReminderStore::load_in(
                tmp.0.join("reminders"),
                &std::collections::HashSet::new(),
            ),
            app_state,
            runner,
            pty: PtyManager::new(),
            desktop: DesktopManager::new(Arc::new(|_| {})),
            host_health: HostHealthMonitor::new(),
            update_manager,
            info_probe_cache: Arc::new(ServerInfoProbeCache::default()),
            artifacts_cache: TabArtifactsCache::default(),
            ws_shutdown: ws_shutdown_rx,
            ws_clients: Mutex::new(HashMap::new()),
        });

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let app = build_router(state);
        let server = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });

        async fn send_http(addr: std::net::SocketAddr, raw: &str) -> String {
            let mut stream = tokio::net::TcpStream::connect(addr).await.unwrap();
            stream.write_all(raw.as_bytes()).await.unwrap();
            let mut resp = String::new();
            stream.read_to_string(&mut resp).await.unwrap();
            resp
        }

        // Unauthenticated request to protected route must return 401 with JSON error.
        let unauth = send_http(
            addr,
            &format!("GET /api/tabs HTTP/1.1\r\nHost: {addr}\r\nConnection: close\r\n\r\n"),
        )
        .await;
        assert!(unauth.starts_with("HTTP/1.1 401"), "got: {unauth}");
        assert!(unauth.contains("Invalid bearer token"), "got: {unauth}");

        // Cross-origin request must be blocked with 403 even with valid bearer token.
        let cross_origin = send_http(
            addr,
            &format!(
                "GET /api/tabs HTTP/1.1\r\nHost: {addr}\r\nAuthorization: Bearer secret\r\nOrigin: https://evil.example\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(
            cross_origin.starts_with("HTTP/1.1 403"),
            "got: {cross_origin}"
        );

        server.abort();

        // parse_required_json rejects empty body with non-JSON Content-Type as 415,
        // and empty body without Content-Type as 400 (not 415).
        let mut plain_headers = HeaderMap::new();
        plain_headers.insert(
            axum::http::header::CONTENT_TYPE,
            "text/plain".parse().unwrap(),
        );
        let err_415 =
            auth::parse_required_json::<serde_json::Value>(&plain_headers, b"").unwrap_err();
        assert_eq!(err_415.status(), StatusCode::UNSUPPORTED_MEDIA_TYPE);

        let err_400 =
            auth::parse_required_json::<serde_json::Value>(&HeaderMap::new(), b"").unwrap_err();
        assert_eq!(err_400.status(), StatusCode::BAD_REQUEST);
    }

    #[test]
    fn file_attachments_stage_download_and_set_safe_headers() {
        use axum::body::to_bytes;
        use axum::extract::Query;

        let _env_guard = crate::sys::failpoint::env_lock();
        let tmp = TempDirGuard::new("agentsterm-file-att-http-test");
        let prev_home = std::env::var_os("AGENTSTERM_HOME");
        std::env::set_var("AGENTSTERM_HOME", &tmp.0);

        struct RestoreHome(Option<std::ffi::OsString>);
        impl Drop for RestoreHome {
            fn drop(&mut self) {
                match &self.0 {
                    Some(v) => std::env::set_var("AGENTSTERM_HOME", v),
                    None => std::env::remove_var("AGENTSTERM_HOME"),
                }
            }
        }
        let _restore = RestoreHome(prev_home);

        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let store = StateStore::open_in(tmp.0.clone());
            let tab = store
                .create_tab("claude", Some("Files"), None, None, None, None, None)
                .unwrap();
            let shell_tab = store
                .create_tab("shell", Some("Shell"), None, None, None, None, None)
                .unwrap();
            let app_state = AppStateBroker::new();
            let (_ws_shutdown_tx, ws_shutdown_rx) = tokio::sync::watch::channel(false);
            let (restart_tx, _restart_rx) = tokio::sync::oneshot::channel();
            let noop_broadcast: BroadcastFn = Arc::new(|_| {});
            let runner = AgentRunner::new(store.clone(), noop_broadcast);
            let update_manager = UpdateManager::new(
                "127.0.0.1".to_string(),
                0,
                None,
                runner.clone(),
                Arc::new(|_| {}),
                restart_tx,
            );
            let state = Arc::new(AppState {
                host: "127.0.0.1".to_string(),
                token_hash: token_digest("test-token"),
                store,
                reminders: ReminderStore::load_in(
                    tmp.0.join("reminders"),
                    &std::collections::HashSet::new(),
                ),
                app_state,
                runner,
                pty: PtyManager::new(),
                desktop: DesktopManager::new(Arc::new(|_| {})),
                host_health: HostHealthMonitor::new(),
                update_manager,
                info_probe_cache: Arc::new(ServerInfoProbeCache::default()),
                artifacts_cache: TabArtifactsCache::default(),
                ws_shutdown: ws_shutdown_rx,
                ws_clients: Mutex::new(HashMap::new()),
            });

            // Uploading a PDF with filename stores sanitized name and returns application/pdf.
            let mut pdf_headers = HeaderMap::new();
            pdf_headers.insert(
                axum::http::header::CONTENT_TYPE,
                "application/pdf".parse().unwrap(),
            );
            let pdf_bytes = b"%PDF-1.7\nhello world\n".to_vec();
            let resp = post_tab_attachment(
                State(state.clone()),
                pdf_headers,
                AxumPath(tab.id.clone()),
                Query(routes::UploadAttachmentQuery {
                    filename: Some("../Q4 Report.pdf".to_string()),
                }),
                pdf_bytes.clone().into(),
            )
            .await;
            assert_eq!(resp.status(), StatusCode::OK);
            let body = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
            let uploaded: crate::protocol::UploadAttachmentResponse =
                serde_json::from_slice(&body).unwrap();
            assert_eq!(uploaded.attachment.name, "Q4_Report.pdf");
            assert_eq!(uploaded.attachment.mime_type, "application/pdf");
            assert_eq!(uploaded.attachment.bytes, pdf_bytes.len() as u64);
            assert!(uploaded
                .attachment
                .path
                .as_deref()
                .unwrap()
                .ends_with("_Q4_Report.pdf"));

            // Downloading a non-image file sets nosniff + Content-Disposition: attachment.
            let dl = get_tab_attachment(AxumPath((tab.id.clone(), uploaded.attachment.id.clone())))
                .await;
            assert_eq!(dl.status(), StatusCode::OK);
            assert_eq!(
                dl.headers()
                    .get(axum::http::header::CONTENT_TYPE)
                    .and_then(|v| v.to_str().ok()),
                Some("application/pdf")
            );
            assert_eq!(
                dl.headers()
                    .get(axum::http::header::X_CONTENT_TYPE_OPTIONS)
                    .and_then(|v| v.to_str().ok()),
                Some("nosniff")
            );
            assert_eq!(
                dl.headers()
                    .get(axum::http::header::CONTENT_DISPOSITION)
                    .and_then(|v| v.to_str().ok()),
                Some("attachment; filename=\"Q4_Report.pdf\"")
            );
            let dl_bytes = to_bytes(dl.into_body(), 1024 * 1024).await.unwrap();
            assert_eq!(dl_bytes.as_ref(), pdf_bytes.as_slice());

            // Shell tabs reject attachments.
            let shell_resp = post_tab_attachment(
                State(state.clone()),
                HeaderMap::new(),
                AxumPath(shell_tab.id.clone()),
                Query(routes::UploadAttachmentQuery { filename: None }),
                b"hello".to_vec().into(),
            )
            .await;
            assert_eq!(shell_resp.status(), StatusCode::BAD_REQUEST);

            // Empty body is rejected.
            let empty_resp = post_tab_attachment(
                State(state),
                HeaderMap::new(),
                AxumPath(tab.id),
                Query(routes::UploadAttachmentQuery {
                    filename: Some("empty.txt".to_string()),
                }),
                Vec::<u8>::new().into(),
            )
            .await;
            assert_eq!(empty_resp.status(), StatusCode::BAD_REQUEST);
        });
    }
}
