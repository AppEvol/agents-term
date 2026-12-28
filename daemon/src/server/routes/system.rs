//! REST handlers that are not about one tab: server info, health, updates, agent models and usage,
//! folders, debug dumps, traces and phone commands (`/api/app`).

use axum::extract::{Extension, Path as AxumPath, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::path::Path;
use std::sync::Arc;

use crate::harnesses::install_startup_command;
use crate::harnesses::models::get_agent_models;
use crate::harnesses::usage::get_agent_usage;
use crate::phone_bridge::DEFAULT_COMMAND_TIMEOUT_MS;
use crate::protocol::{
    AgentKind, AppCommandErrorResponse, AppCommandRequest, DaemonRollbackRequest,
    DaemonUpdateRequest, DebugDumpUploadRequest, ErrorResponse, OkResponse, ShellMode,
    SingleTabResponse, StartTraceRequest, WsServerEvent,
};
use crate::store::StateStore;
use crate::sys::config::traces_dir;
use crate::sys::log::log_info;
use crate::sys::trace;

use super::super::auth::{
    error_status, json_status, parse_optional_json, reject_non_json_content_type,
};
use super::super::debug_dumps::{list_debug_dumps_async, save_debug_dump_async};
use super::super::fs::list_directories_async;
use super::super::{spawn_trace_sampler, start_trace_async, stop_trace_async, AppState, RequestId};
use super::create_tab_error_response;

pub(in crate::server) async fn get_info(
    State(st): State<Arc<AppState>>,
    Query(params): Query<HashMap<String, String>>,
) -> Response {
    let refresh = matches!(
        params.get("refresh").map(String::as_str),
        Some("1" | "true")
    );
    let info = if refresh {
        st.server_info_refreshed().await
    } else {
        st.server_info().await
    };
    json_status(StatusCode::OK, info)
}

pub(in crate::server) async fn get_system_health(State(st): State<Arc<AppState>>) -> Response {
    match st.host_health.collect_details_async().await {
        Some(details) => json_status(StatusCode::OK, details),
        None => error_status(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Failed to read host CPU and memory metrics",
        ),
    }
}

pub(in crate::server) async fn get_daemon_update(State(st): State<Arc<AppState>>) -> Response {
    json_status(StatusCode::OK, st.update_manager.status_async().await)
}

pub(in crate::server) async fn post_daemon_update(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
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
            req.when_busy,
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

pub(in crate::server) async fn delete_daemon_update(State(st): State<Arc<AppState>>) -> Response {
    match st.update_manager.cancel_update().await {
        Ok(payload) => json_status(StatusCode::OK, payload),
        Err(err) => {
            let status =
                StatusCode::from_u16(err.http_status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            json_status(status, err.to_json())
        }
    }
}

pub(in crate::server) async fn post_daemon_rollback(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let req: DaemonRollbackRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    match st.update_manager.start_rollback(req.when_busy).await {
        Ok(payload) => json_status(StatusCode::ACCEPTED, payload),
        Err(err) => {
            let status =
                StatusCode::from_u16(err.http_status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            json_status(status, err.to_json())
        }
    }
}

pub(in crate::server) async fn get_models(
    AxumPath(agent): AxumPath<String>,
    Query(params): Query<HashMap<String, String>>,
) -> Response {
    let refresh = matches!(
        params.get("refresh").map(String::as_str),
        Some("1" | "true")
    );
    json_status(StatusCode::OK, get_agent_models(&agent, refresh).await)
}

pub(in crate::server) async fn get_usage(AxumPath(agent): AxumPath<String>) -> Response {
    json_status(StatusCode::OK, get_agent_usage(&agent).await)
}

/// Opens a PTY terminal tab in the home folder that runs a coding-agent harness's official
/// remote installer and then leaves an interactive shell.
pub(in crate::server) async fn post_agent_install(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(agent): AxumPath<String>,
) -> Response {
    if let Err(resp) = reject_non_json_content_type(&headers, false) {
        return *resp;
    }
    let Some(harness) = crate::harnesses::get(&agent) else {
        return error_status(StatusCode::BAD_REQUEST, "Unknown or non-installable agent");
    };
    let title = format!("Install · {}", harness.label());
    let resolved_cwd = match StateStore::resolve_new_tab_cwd_async(None).await {
        Ok(cwd) => cwd,
        Err(err) => return create_tab_error_response(err),
    };
    let startup_cmd = install_startup_command(harness);
    let tab = {
        let _ws_guard = st.store.lock_workspace_publish();
        let tab = match st.store.create_tab_with_resolved_cwd(
            AgentKind::SHELL,
            Some(&title),
            resolved_cwd,
            None,
            None,
            None,
            Some(ShellMode::Pty),
        ) {
            Ok(tab) => tab,
            Err(err) => return create_tab_error_response(err),
        };
        st.pty.set_startup_command(&tab.id, &startup_cmd);
        st.artifacts_cache.seed_empty(tab.id.clone());
        st.broadcast_event(&WsServerEvent::TabCreated { tab: tab.clone() });
        tab
    };
    json_status(StatusCode::OK, SingleTabResponse { tab })
}

pub(in crate::server) async fn get_fs(Query(params): Query<HashMap<String, String>>) -> Response {
    let path = params.get("path").cloned();
    let query = params.get("q").cloned();
    let limit = params
        .get("limit")
        .and_then(|v| v.trim().parse::<usize>().ok());
    let res = list_directories_async(path, query, limit).await;
    json_status(StatusCode::OK, res)
}

pub(in crate::server) async fn get_dumps() -> Response {
    let res = list_debug_dumps_async().await;
    json_status(StatusCode::OK, res)
}

pub(in crate::server) async fn post_dumps(headers: HeaderMap, body: axum::body::Bytes) -> Response {
    let req: DebugDumpUploadRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    match save_debug_dump_async(req).await {
        Ok(res) => json_status(StatusCode::OK, res),
        Err(_) => json_status(StatusCode::OK, OkResponse { ok: false }),
    }
}

pub(in crate::server) async fn get_app_status(State(st): State<Arc<AppState>>) -> Response {
    st.phone_bridge.wait_for_hello().await;
    json_status(StatusCode::OK, st.phone_bridge.status())
}

pub(in crate::server) async fn post_app_command(
    State(st): State<Arc<AppState>>,
    req_id: Option<Extension<RequestId>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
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
    let preferred_id = req_id.as_ref().map(|Extension(r)| r.0.as_str());

    match st
        .phone_bridge
        .request_with_id(command, args, timeout_ms, preferred_id)
        .await
    {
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

/// Starts recording a Perfetto trace into `dir` (default: the daemon's `traces` folder).
pub(in crate::server) async fn post_debug_trace(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let req: StartTraceRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let dir = match req.dir {
        None => traces_dir(),
        Some(dir) if Path::new(&dir).is_absolute() => dir.into(),
        Some(_) => return error_status(StatusCode::BAD_REQUEST, "dir must be an absolute path"),
    };
    match start_trace_async(dir).await {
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
pub(in crate::server) async fn delete_debug_trace() -> Response {
    match stop_trace_async().await {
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

pub(in crate::server) async fn not_found() -> Response {
    error_status(StatusCode::NOT_FOUND, "Unknown endpoint")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::FsListResponse;
    use crate::sys::util::TempDirGuard;

    #[tokio::test]
    async fn get_fs_route_parses_query_and_limit_params() {
        let tmp = TempDirGuard::new("agentsterm-route-fs");
        for name in ["alpha-app", "beta-app", "gamma-app", "other"] {
            std::fs::create_dir(tmp.as_path().join(name)).expect("create dir");
        }

        let mut params = HashMap::new();
        params.insert(
            "path".to_string(),
            tmp.as_path().to_string_lossy().to_string(),
        );
        params.insert("q".to_string(), "app".to_string());
        params.insert("limit".to_string(), "2".to_string());

        let resp = get_fs(Query(params)).await;
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(resp.into_body(), usize::MAX)
            .await
            .expect("body");
        let parsed: FsListResponse = serde_json::from_slice(&bytes).expect("json");
        assert!(parsed.exists);
        assert!(parsed.truncated);
        assert_eq!(parsed.total_count, 3);
        let names: Vec<&str> = parsed.directories.iter().map(|d| d.name.as_str()).collect();
        assert_eq!(names, vec!["alpha-app", "beta-app"]);

        // Invalid limit falls back cleanly to default cap without failing the request.
        let mut invalid_params = HashMap::new();
        invalid_params.insert(
            "path".to_string(),
            tmp.as_path().to_string_lossy().to_string(),
        );
        invalid_params.insert("limit".to_string(), "not-a-number".to_string());
        let resp2 = get_fs(Query(invalid_params)).await;
        assert_eq!(resp2.status(), StatusCode::OK);
        let bytes2 = axum::body::to_bytes(resp2.into_body(), usize::MAX)
            .await
            .expect("body");
        let parsed2: FsListResponse = serde_json::from_slice(&bytes2).expect("json");
        assert!(!parsed2.truncated);
        assert_eq!(parsed2.total_count, 4);
        assert_eq!(parsed2.directories.len(), 4);
    }

    fn test_app_state(
        tmp: &TempDirGuard,
    ) -> (Arc<AppState>, Arc<std::sync::Mutex<Vec<WsServerEvent>>>) {
        use crate::desktop::DesktopManager;
        use crate::phone_bridge::PhoneBridge;
        use crate::pty::PtyManager;
        use crate::reminders::ReminderStore;
        use crate::runner::{AgentRunner, BroadcastFn};
        use crate::server::health::HostHealthMonitor;
        use crate::server::info::ServerInfoProbeCache;
        use crate::server::TabArtifactsCache;
        use crate::update::UpdateManager;
        use std::collections::HashSet;
        use std::sync::Mutex;

        let store = StateStore::open_in(tmp.0.clone());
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
            store,
            reminders: ReminderStore::load_in(tmp.0.clone(), &HashSet::new()),
            phone_bridge: PhoneBridge::new(),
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
        (state, events)
    }

    #[tokio::test]
    async fn post_agent_install_opens_pty_tab_validates_agent_and_enforces_tab_limit() {
        let tmp = TempDirGuard::new("agentsterm-route-agent-install");
        let (state, _events) = test_app_state(&tmp);
        let headers = HeaderMap::new();

        // Unknown and shell agents are rejected with 400.
        for bad in ["shell", "unknown", ""] {
            let resp = post_agent_install(
                State(state.clone()),
                headers.clone(),
                AxumPath(bad.to_string()),
            )
            .await;
            assert_eq!(resp.status(), StatusCode::BAD_REQUEST, "agent={bad}");
        }

        // Valid harness creates a PTY shell tab titled "Install · <Label>".
        let resp = post_agent_install(
            State(state.clone()),
            headers.clone(),
            AxumPath("claude".to_string()),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(resp.into_body(), usize::MAX)
            .await
            .expect("body");
        let parsed: SingleTabResponse = serde_json::from_slice(&bytes).expect("json");
        assert_eq!(parsed.tab.agent, AgentKind::shell());
        assert_eq!(parsed.tab.shell_mode, Some(ShellMode::Pty));
        assert_eq!(parsed.tab.title, "Install · Claude");

        // Fill remaining tab slots up to MAX_OPEN_TABS and verify 409 Conflict.
        for _ in 1..crate::store::MAX_OPEN_TABS {
            state
                .store
                .create_tab("claude", None, None, None, None, None, None)
                .expect("create tab");
        }
        let full =
            post_agent_install(State(state.clone()), headers, AxumPath("codex".to_string())).await;
        assert_eq!(full.status(), StatusCode::CONFLICT);
    }

    #[tokio::test]
    async fn get_info_includes_install_commands_and_supports_refresh_param() {
        let tmp = TempDirGuard::new("agentsterm-route-info-refresh");
        let (state, _events) = test_app_state(&tmp);

        let mut params = HashMap::new();
        params.insert("refresh".to_string(), "1".to_string());
        let resp = get_info(State(state), Query(params)).await;
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(resp.into_body(), usize::MAX)
            .await
            .expect("body");
        let info: crate::protocol::ServerInfo = serde_json::from_slice(&bytes).expect("json");
        let claude = info
            .agents
            .iter()
            .find(|a| a.agent_type == AgentKind::claude())
            .expect("claude agent");
        assert_eq!(
            claude.install_command.as_deref(),
            Some("curl -fsSL https://claude.ai/install.sh | bash")
        );
        let codex = info
            .agents
            .iter()
            .find(|a| a.agent_type == AgentKind::codex())
            .expect("codex agent");
        assert_eq!(
            codex.install_command.as_deref(),
            Some("curl -fsSL https://chatgpt.com/codex/install.sh | sh")
        );
        let agy = info
            .agents
            .iter()
            .find(|a| a.agent_type == AgentKind::agy())
            .expect("agy agent");
        assert_eq!(
            agy.install_command.as_deref(),
            Some("curl -fsSL https://antigravity.google/cli/install.sh | bash")
        );
        let shell = info
            .agents
            .iter()
            .find(|a| a.agent_type == AgentKind::shell())
            .expect("shell agent");
        assert_eq!(shell.install_command, None);
    }
}
