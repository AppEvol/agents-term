use axum::extract::{Path as AxumPath, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::fs;
use std::path::Path;
use std::sync::Arc;

use crate::app_state::DEFAULT_COMMAND_TIMEOUT_MS;
use crate::content::artifacts::{
    artifact_filename, create_artifact, get_artifact, publish_artifact_to_gist,
    read_artifact_content, update_artifact, ArtifactError, PublishGistError, MAX_ARTIFACTS_PER_TAB,
    MAX_ARTIFACT_BYTES,
};
use crate::content::attachments::{
    check_unstaged_quota, find_attachment, referenced_attachment_ids, resolve_attachments_async,
    stage_attachment, sweep_stale_uploads, StageError, MAX_ATTACHMENT_BYTES,
    MAX_UNSTAGED_ATTACHMENTS_PER_TAB,
};
use crate::content::skills::validate_skills;
use crate::harnesses::models::get_agent_models;
use crate::harnesses::turn::parse_optional_model_name;
use crate::harnesses::usage::get_agent_usage;
use crate::protocol::{
    normalize_client_mutation_id, AppCommandErrorResponse, AppCommandRequest, ArtifactsResponse,
    ClosedTabsResponse, CreateArtifactRequest, CreateTabRequest, DaemonRollbackRequest,
    DaemonUpdateRequest, DebugDumpUploadRequest, DebugDumpsListResponse, DeleteTabResponse,
    ErrorResponse, FsListResponse, InterruptTabRequest, MessageAttachment, MessageSkillInput,
    OkResponse, PatchOption, PublishArtifactGistRequest, PublishArtifactGistResponse,
    QueueActionResponse, ReviveTabResponse, SendMessageRequest, SendStdinRequest,
    SingleArtifactResponse, SingleTabResponse, StartTraceRequest, TabMessagesResponse, TabPatch,
    TabRecord, ToolCallResponse, UpdateArtifactRequest, UpdateTabRequest, UploadAttachmentResponse,
    WsServerEvent,
};
use crate::store::{
    validate_working_dir_async, CreateTabError, EnqueueMessageError, MutationOutcome,
    ReviveTabError, DEFAULT_MESSAGES_PAGE_LIMIT, MAX_OPEN_TABS, MAX_QUEUED_MESSAGES_PER_TAB,
};
use crate::sys::config::traces_dir;
use crate::sys::log::{log_info, log_warn};
use crate::sys::trace;

use super::auth::{
    error_status, json_status, parse_optional_json, parse_required_json,
    reject_non_json_content_type, unauthorized,
};
use super::debug_dumps::{list_debug_dumps, list_directories, save_debug_dump};
use super::{spawn_trace_sampler, AppState};

pub(super) async fn get_info(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(StatusCode::OK, st.server_info().await)
}

pub(super) async fn get_daemon_update(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(StatusCode::OK, st.update_manager.status_async().await)
}

pub(super) async fn post_daemon_update(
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

pub(super) async fn delete_daemon_update(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Response {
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

pub(super) async fn post_daemon_rollback(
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

pub(super) async fn get_models(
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

pub(super) async fn get_usage(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(agent): AxumPath<String>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(StatusCode::OK, get_agent_usage(&agent).await)
}

pub(super) async fn get_fs(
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

pub(super) async fn get_dumps(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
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

pub(super) async fn post_dumps(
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

pub(super) async fn get_app_status(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    st.app_state.wait_for_hello().await;
    json_status(StatusCode::OK, st.app_state.status())
}

pub(super) async fn post_app_command(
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

pub(super) async fn get_tabs(State(st): State<Arc<AppState>>, headers: HeaderMap) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    json_status(StatusCode::OK, st.store.list_tabs())
}

pub(super) async fn post_tabs(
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
    let tab = match st
        .store
        .create_tab_async(
            agent,
            req.title.as_deref(),
            req.cwd.as_deref(),
            req.permission_mode.as_deref(),
            model.as_deref(),
            req.system_prompt.as_deref(),
            req.shell_mode.as_deref(),
        )
        .await
    {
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

pub(super) async fn patch_tab(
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
        match validate_working_dir_async(cwd.to_string()).await {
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
    if let Some(pinned) = req.pinned {
        patch.pinned = Some(pinned);
    }

    if let Some(updated) = st.store.update_tab(&tab_id, patch) {
        if system_prompt_changed {
            st.runner.mark_system_prompt_updated(&tab_id);
        }
        if cwd_changed && existing.is_shell() && !st.runner.is_running(&tab_id) {
            st.runner.reset_shell_session(&tab_id).await;
        }
        st.runner.clear_pending_status_detail(&tab_id, false);
        st.broadcast_event(&WsServerEvent::TabUpdated {
            tab: updated.clone(),
        });
        json_status(StatusCode::OK, SingleTabResponse { tab: updated })
    } else {
        error_status(StatusCode::NOT_FOUND, "Tab not found")
    }
}

pub(super) async fn delete_tab(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    st.runner.kill_if_running(&tab_id).await;
    let (closed_tab, pruned_tab_ids) = {
        let _pub_guard = st.store.lock_publish();
        let (closed_tab, pruned_tab_ids) = st.store.delete_tab(&tab_id).unzip();
        let pruned_tab_ids = pruned_tab_ids.unwrap_or_default();
        st.clear_tab_subscriptions(&tab_id);
        st.broadcast_event(&WsServerEvent::TabDeleted {
            tab_id: tab_id.clone(),
            closed_tab: closed_tab.clone(),
            pruned_tab_ids: pruned_tab_ids.clone(),
        });
        (closed_tab, pruned_tab_ids)
    };
    st.artifacts_cache.invalidate(&tab_id);
    st.artifacts_cache.invalidate_many(&pruned_tab_ids);
    st.pty.kill_and_remove(&tab_id).await;
    json_status(
        StatusCode::OK,
        DeleteTabResponse {
            ok: true,
            closed_tab,
            pruned_tab_ids,
        },
    )
}

pub(super) async fn get_closed_tabs(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Response {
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

pub(super) async fn post_revive_closed_tab(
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
    let revived = {
        let _pub_guard = st.store.lock_publish();
        match st.store.revive_tab(&tab_id) {
            Ok(tab) => {
                let snap = st.store.get_tab_messages_page(
                    &tab_id,
                    None,
                    None,
                    Some(DEFAULT_MESSAGES_PAGE_LIMIT),
                );
                st.broadcast_event(&WsServerEvent::TabCreated { tab: tab.clone() });
                Ok((tab, snap))
            }
            Err(err) => Err(err),
        }
    };
    match revived {
        Ok((tab, snap)) => {
            let (messages, has_more, total_count, seq, stream_epoch) = match snap {
                Some(s) => (
                    s.page
                        .messages
                        .iter()
                        .map(|m| m.to_wire_summary())
                        .collect(),
                    s.page.has_more,
                    s.page.total_count,
                    s.seq,
                    s.stream_epoch,
                ),
                None => (Vec::new(), false, 0, tab.seq, st.store.stream_epoch()),
            };
            let artifacts = st.list_tab_artifacts(&tab_id).await;
            json_status(
                StatusCode::OK,
                ReviveTabResponse {
                    tab,
                    messages,
                    artifacts,
                    has_more,
                    total_count,
                    seq,
                    stream_epoch,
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
pub(super) struct TabMessagesQuery {
    #[serde(default)]
    after_seq: Option<u64>,
    #[serde(default)]
    before: Option<String>,
    #[serde(default)]
    limit: Option<usize>,
}

pub(super) async fn get_tab_messages(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    Query(query): Query<TabMessagesQuery>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Some(snap) = st.store.get_tab_messages_page(
        &tab_id,
        query.after_seq,
        query.before.as_deref(),
        query.limit,
    ) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    let messages = snap
        .page
        .messages
        .iter()
        .map(|m| m.to_wire_summary())
        .collect();
    let artifacts = st.list_tab_artifacts(&tab_id).await;
    json_status(
        StatusCode::OK,
        TabMessagesResponse {
            tab: snap.tab,
            messages,
            artifacts,
            has_more: snap.page.has_more,
            total_count: snap.page.total_count,
            incremental: snap.page.incremental,
            seq: snap.seq,
            stream_epoch: snap.stream_epoch,
            prev_message_id: snap.page.prev_message_id,
        },
    )
}

pub(super) async fn get_tab_message_tool_call(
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

pub(super) async fn post_tab_messages(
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
    let client_mutation_id = match normalize_client_mutation_id(req.client_mutation_id.as_deref()) {
        Ok(id) => id,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    if let Some(ref mut_id) = client_mutation_id {
        if let Some(existing) = st.store.resolve_mutation_send_response(&tab_id, mut_id) {
            return json_status(StatusCode::OK, existing);
        }
    }
    let text = req.text.as_deref().map(str::trim).unwrap_or("");
    let attachments = match message_attachments(&tab, req.attachments.unwrap_or_default()).await {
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
        client_mutation_id.as_deref(),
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
async fn message_attachments(
    tab: &TabRecord,
    items: Vec<String>,
) -> Result<Vec<MessageAttachment>, String> {
    let attachments = resolve_attachments_async(tab.id.clone(), items).await?;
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

pub(super) async fn post_tab_attachment(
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

pub(super) async fn get_tab_attachment(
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

pub(super) async fn get_tab_artifacts(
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

pub(super) async fn post_tab_artifact(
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
            {
                let _pub_guard = st.store.lock_publish();
                if let Some(seq) = st.store.bump_tab_seq(&tab_id) {
                    st.broadcast_event(&WsServerEvent::ArtifactCreated {
                        tab_id,
                        seq,
                        artifact: artifact.clone(),
                    });
                }
            }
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

pub(super) async fn get_tab_artifact(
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

pub(super) async fn put_tab_artifact(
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
            {
                let _pub_guard = st.store.lock_publish();
                if let Some(seq) = st.store.bump_tab_seq(&tab_id) {
                    st.broadcast_event(&WsServerEvent::ArtifactUpdated {
                        tab_id,
                        seq,
                        artifact: artifact.clone(),
                    });
                }
            }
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

pub(super) async fn get_tab_artifact_content(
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

pub(super) async fn post_tab_artifact_publish_gist(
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
                {
                    let _pub_guard = st.store.lock_publish();
                    if let Some(seq) = st.store.bump_tab_seq(&tab_id) {
                        st.broadcast_event(&WsServerEvent::ArtifactUpdated {
                            tab_id,
                            seq,
                            artifact: artifact.clone(),
                        });
                    }
                }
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

pub(super) async fn delete_tab_queue_item(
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
    let updated = st.runner.remove_queued_message(&tab_id, &item_id).await;
    json_status(
        StatusCode::OK,
        QueueActionResponse {
            ok: true,
            tab: updated,
        },
    )
}

/// Opens a terminal tab, in the agent tab's folder, that runs the agent CLI's sign-in command.
pub(super) async fn post_tab_sign_in(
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
    let tab = match st
        .store
        .create_tab_async(
            "shell",
            Some(&title),
            Some(&agent_tab.cwd),
            None,
            None,
            None,
            Some("pty"),
        )
        .await
    {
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

pub(super) async fn post_tab_interrupt(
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
    let client_mutation_id = match normalize_client_mutation_id(req.client_mutation_id.as_deref()) {
        Ok(id) => id,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    if let Some(ref mut_id) = client_mutation_id {
        if matches!(
            st.store.lookup_mutation(&tab_id, mut_id),
            Some(MutationOutcome::Turn { .. } | MutationOutcome::Removed)
        ) {
            return json_status(
                StatusCode::OK,
                QueueActionResponse {
                    ok: true,
                    tab: st.store.get_tab(&tab_id),
                },
            );
        }
    }
    let attachments = match message_attachments(&tab, req.attachments.unwrap_or_default()).await {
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
        client_mutation_id.as_deref(),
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

pub(super) async fn post_tab_stdin(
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

pub(super) async fn post_tab_read(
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
    let Some(existing) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if !existing.unread {
        return json_status(StatusCode::OK, OkResponse { ok: true });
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

/// Starts recording a Perfetto trace into `dir` (default: the daemon's `traces` folder).
pub(super) async fn post_debug_trace(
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
pub(super) async fn delete_debug_trace(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Response {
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

pub(super) async fn not_found() -> Response {
    error_status(StatusCode::NOT_FOUND, "Unknown endpoint")
}
