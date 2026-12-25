//! REST handlers for the tab lifecycle, plus queued messages, sign-in, interrupt, stdin and read
//! state. Sending and reading messages is in `messages.rs`.

use axum::extract::{Path as AxumPath, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use std::sync::Arc;

use crate::harnesses::turn::parse_optional_model_name;
use crate::protocol::{
    normalize_client_mutation_id, AgentKind, ClosedTabsResponse, CreateTabRequest,
    DeleteTabResponse, InterruptTabRequest, OkResponse, PatchOption, QueueActionResponse,
    ReviveTabResponse, SendStdinRequest, ShellMode, SingleTabResponse, TabPatch, TabStatus,
    UpdateQueuedMessageRequest, UpdateTabRequest, WsServerEvent,
};
use crate::reminders::ReminderStoreError;
use crate::runner::InterruptRequest;
use crate::store::{
    CreateTabError, MutationOutcome, ReviveTabError, StateStore, TabPublishLock,
    UpdateQueuedMessageError, UpdateTabError, DEFAULT_MESSAGES_PAGE_LIMIT, MAX_OPEN_TABS,
};
use crate::sys::log::log_warn;
use crate::sys::working_dir::validate_working_dir_async;

use super::super::auth::{
    error_status, json_status, parse_optional_json, reject_non_json_content_type,
};
use super::super::AppState;
use super::{
    create_tab_error_response, dedup_note_ids, enqueue_error_response, message_attachments,
    message_reply_to, message_skills, reminder_error_response,
};

pub(in crate::server) async fn get_tabs(State(st): State<Arc<AppState>>) -> Response {
    json_status(StatusCode::OK, st.store.list_tabs())
}

fn validate_tab_note_checkout_preconditions(
    st: &AppState,
    attached_notes: &[crate::protocol::ReminderNote],
    attached_note_ids: &[String],
) -> Option<Response> {
    if st.store.open_tab_count() >= MAX_OPEN_TABS {
        return Some(create_tab_error_response(
            CreateTabError::OpenTabLimitReached,
        ));
    }
    let pushed_ids: std::collections::HashSet<&str> =
        attached_notes.iter().map(|n| n.id.trim()).collect();
    for note in attached_notes {
        if let Some(existing) = st.reminders.get(note.id.trim()) {
            if let Some(owner) = existing.locked_by_tab_id {
                return Some(reminder_error_response(ReminderStoreError::NoteLocked {
                    note_id: note.id.clone(),
                    owner_tab_id: owner,
                }));
            }
        }
    }
    for nid in attached_note_ids {
        if pushed_ids.contains(nid.as_str()) {
            continue;
        }
        match st.reminders.get(nid) {
            None => {
                return Some(reminder_error_response(ReminderStoreError::NotFound(
                    nid.clone(),
                )))
            }
            Some(note) => {
                if let Some(owner) = note.locked_by_tab_id {
                    return Some(reminder_error_response(ReminderStoreError::NoteLocked {
                        note_id: nid.clone(),
                        owner_tab_id: owner,
                    }));
                }
            }
        }
    }
    None
}

pub(in crate::server) async fn post_tabs(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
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
    let attached_note_ids = dedup_note_ids(req.attached_note_ids.as_deref().unwrap_or(&[]));
    let attached_notes = req.attached_notes.unwrap_or_default();
    let has_attached_notes = !attached_note_ids.is_empty() || !attached_notes.is_empty();
    if has_attached_notes && agent == AgentKind::SHELL {
        return error_status(StatusCode::BAD_REQUEST, "Shell tabs cannot attach notes");
    }
    let is_pty_shell = agent == AgentKind::SHELL && req.shell_mode == Some(ShellMode::Pty);
    let requested_cwd = if is_pty_shell {
        None
    } else {
        req.cwd.as_deref()
    };
    let resolved_cwd = match StateStore::resolve_new_tab_cwd_async(requested_cwd).await {
        Ok(cwd) => cwd,
        Err(err) => return create_tab_error_response(err),
    };
    let tab = {
        let _ws_guard = st.store.lock_workspace_publish();
        if has_attached_notes {
            if let Some(resp) =
                validate_tab_note_checkout_preconditions(&st, &attached_notes, &attached_note_ids)
            {
                return resp;
            }
        }
        let prev_active = st.store.active_tab_id();
        let mut tab = match st.store.create_tab_with_resolved_cwd(
            agent,
            req.title.as_deref(),
            resolved_cwd,
            req.permission_mode,
            model.as_deref(),
            req.system_prompt.as_deref(),
            req.shell_mode,
        ) {
            Ok(tab) => tab,
            Err(err) => return create_tab_error_response(err),
        };
        let locked_notes = if has_attached_notes {
            match st
                .reminders
                .checkout_notes_for_tab(&tab.id, &attached_notes, &attached_note_ids)
            {
                Ok(notes) => {
                    let final_ids: Vec<String> = notes.iter().map(|n| n.id.clone()).collect();
                    if let Some(updated) = st.store.attach_notes_to_tab(&tab.id, &final_ids) {
                        tab = updated;
                    }
                    notes
                }
                Err(err) => {
                    st.store.discard_tab(&tab.id, prev_active.as_deref());
                    return reminder_error_response(err);
                }
            }
        } else {
            Vec::new()
        };
        st.artifacts_cache.seed_empty(tab.id.clone());
        st.broadcast_event(&WsServerEvent::TabCreated { tab: tab.clone() });
        for reminder in locked_notes {
            st.broadcast_event(&WsServerEvent::ReminderUpdated { reminder });
        }
        tab
    };
    json_status(StatusCode::OK, SingleTabResponse { tab })
}

async fn resolve_patch_tab_cwd(
    st: &AppState,
    existing: &crate::protocol::TabRecord,
    raw_cwd: Option<&str>,
) -> Result<Option<String>, Box<Response>> {
    let Some(cwd) = raw_cwd.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    if existing.is_pty_shell() {
        return Err(Box::new(error_status(
            StatusCode::BAD_REQUEST,
            UpdateTabError::PtyFolderUnsupported.to_string(),
        )));
    }
    let valid = validate_working_dir_async(cwd.to_string())
        .await
        .map_err(|err| Box::new(error_status(StatusCode::BAD_REQUEST, err)))?;
    if valid == existing.cwd {
        return Ok(None);
    }
    if st.runner.is_running(&existing.id) {
        return Err(Box::new(error_status(
            StatusCode::CONFLICT,
            UpdateTabError::TabRunning.to_string(),
        )));
    }
    if existing.message_count > 0
        || existing.session_ref.is_some()
        || !existing.queued_messages.is_empty()
    {
        return Err(Box::new(error_status(
            StatusCode::CONFLICT,
            UpdateTabError::HasMessages.to_string(),
        )));
    }
    Ok(Some(valid))
}

pub(in crate::server) async fn patch_tab(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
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
    let new_cwd = match resolve_patch_tab_cwd(&st, &existing, req.cwd.as_deref()).await {
        Ok(cwd) => cwd,
        Err(resp) => return *resp,
    };
    let cwd_changed = new_cwd.is_some();
    patch.cwd = new_cwd;
    if let Some(pm) = req.permission_mode {
        patch.permission_mode = Some(pm);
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
    if let Some(status) = req.status {
        if matches!(status, TabStatus::Done | TabStatus::Idle)
            && !st.runner.is_running(&tab_id)
            && !existing.is_shell()
            && (status != TabStatus::Done || existing.queued_messages.is_empty())
        {
            patch.status = Some(status);
            patch.status_detail = Some(if status == TabStatus::Done {
                Some("Task finished".to_string())
            } else {
                None
            });
            if status == TabStatus::Done {
                patch.interrupted_by_restart = Some(false);
            }
        }
    }
    if let Some(pinned) = req.pinned {
        patch.pinned = Some(pinned);
    }
    if req.interrupted_by_restart == Some(false) {
        patch.interrupted_by_restart = Some(false);
    }

    match st.store.update_tab_checked(&tab_id, patch) {
        Ok(updated) => {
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
        }
        Err(UpdateTabError::NotFound) => error_status(StatusCode::NOT_FOUND, "Tab not found"),
        Err(UpdateTabError::PtyFolderUnsupported) => error_status(
            StatusCode::BAD_REQUEST,
            UpdateTabError::PtyFolderUnsupported.to_string(),
        ),
        Err(err @ (UpdateTabError::TabRunning | UpdateTabError::HasMessages)) => {
            error_status(StatusCode::CONFLICT, err.to_string())
        }
    }
}

pub(in crate::server) async fn delete_tab(
    State(st): State<Arc<AppState>>,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    st.runner.kill_if_running(&tab_id).await;
    let (closed_tab, pruned_tab_ids) = {
        let _ws_guard = st.store.lock_workspace_publish();
        let tab_pub = st.store.tab_publish_lock(&tab_id);
        let _tab_guard = tab_pub.as_ref().map(TabPublishLock::lock);
        let (closed_tab, pruned_tab_ids) = st.store.delete_tab(&tab_id).unzip();
        let pruned_tab_ids = pruned_tab_ids.unwrap_or_default();
        let released_notes = match st.reminders.unlock_all_for_tab(&tab_id) {
            Ok(notes) => notes,
            Err(err) => {
                log_warn(&format!(
                    "Failed releasing reminder locks for closed tab {tab_id}: {err}"
                ));
                Vec::new()
            }
        };
        st.clear_tab_subscriptions(&tab_id);
        st.broadcast_event(&WsServerEvent::TabDeleted {
            tab_id: tab_id.clone(),
            closed_tab: closed_tab.clone(),
            pruned_tab_ids: pruned_tab_ids.clone(),
        });
        for reminder in released_notes {
            st.broadcast_event(&WsServerEvent::ReminderUpdated { reminder });
        }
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

pub(in crate::server) async fn get_closed_tabs(State(st): State<Arc<AppState>>) -> Response {
    json_status(
        StatusCode::OK,
        ClosedTabsResponse {
            closed_tabs: st.store.list_closed_tabs(),
        },
    )
}

pub(in crate::server) async fn post_revive_closed_tab(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    if let Err(resp) = reject_non_json_content_type(&headers, false) {
        return *resp;
    }
    let revived = {
        let _ws_guard = st.store.lock_workspace_publish();
        let tab_pub = st.store.tab_publish_lock(&tab_id);
        let _tab_guard = tab_pub.as_ref().map(TabPublishLock::lock);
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
            let (messages, pinned_messages, has_more, total_count, seq, stream_epoch) = match snap {
                Some(s) => (
                    s.page
                        .messages
                        .iter()
                        .map(|m| m.to_wire_summary())
                        .collect(),
                    s.pinned_messages,
                    s.page.has_more,
                    s.page.total_count,
                    s.seq,
                    s.stream_epoch,
                ),
                None => (
                    Vec::new(),
                    Vec::new(),
                    false,
                    0,
                    tab.seq,
                    st.store.stream_epoch(),
                ),
            };
            let artifacts = st.list_tab_artifacts(&tab_id).await;
            json_status(
                StatusCode::OK,
                ReviveTabResponse {
                    tab,
                    messages,
                    artifacts,
                    pinned_messages,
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

pub(in crate::server) async fn patch_tab_queue_item(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, item_id)): AxumPath<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    let req: UpdateQueuedMessageRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let text = req.text.as_deref().map(str::trim).unwrap_or("");
    let attachments = match message_attachments(&tab, req.attachments.unwrap_or_default()).await {
        Ok(found) => found,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    let reply_to = match message_reply_to(&st.store, &tab, req.reply_to_message_id.as_deref()) {
        Ok(found) => found,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    if text.is_empty() && attachments.is_empty() {
        return error_status(StatusCode::BAD_REQUEST, "Message text cannot be empty");
    }
    match st
        .runner
        .update_queued_message(&tab_id, &item_id, text, &attachments, reply_to)
        .await
    {
        Ok(updated) => json_status(
            StatusCode::OK,
            QueueActionResponse {
                ok: true,
                tab: Some(updated),
            },
        ),
        Err(UpdateQueuedMessageError::TabNotFound) => {
            error_status(StatusCode::NOT_FOUND, "Tab not found")
        }
        Err(UpdateQueuedMessageError::QueuedMessageNotFound) => error_status(
            StatusCode::NOT_FOUND,
            "Queued message is no longer in the queue",
        ),
    }
}

pub(in crate::server) async fn delete_tab_queue_item(
    State(st): State<Arc<AppState>>,
    AxumPath((tab_id, item_id)): AxumPath<(String, String)>,
) -> Response {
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

/// Opens a terminal tab in the home folder that runs the agent CLI's sign-in command.
pub(in crate::server) async fn post_tab_sign_in(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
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
    let resolved_cwd = match StateStore::resolve_new_tab_cwd_async(None).await {
        Ok(cwd) => cwd,
        Err(err) => return create_tab_error_response(err),
    };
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
        st.pty
            .set_startup_command(&tab.id, harness.sign_in_command());
        st.artifacts_cache.seed_empty(tab.id.clone());
        st.broadcast_event(&WsServerEvent::TabCreated { tab: tab.clone() });
        tab
    };
    json_status(StatusCode::OK, SingleTabResponse { tab })
}

pub(in crate::server) async fn post_tab_interrupt(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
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
    let reply_to = match message_reply_to(&st.store, &tab, req.reply_to_message_id.as_deref()) {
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
    if reply_to.is_some() && text.is_none() && attachments.is_empty() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Reply requires message text or an image attachment",
        );
    }
    if let Err(err) = st.runner.interrupt_request(InterruptRequest {
        tab_id: &tab_id,
        process_queue,
        text,
        override_permission_mode: req.override_permission_mode,
        attachments: &attachments,
        skills: &skills,
        reply_to: reply_to.as_ref(),
        client_mutation_id: client_mutation_id.as_deref(),
    }) {
        return enqueue_error_response(err);
    }
    json_status(
        StatusCode::OK,
        QueueActionResponse {
            ok: true,
            tab: st.store.get_tab(&tab_id),
        },
    )
}

pub(in crate::server) async fn post_tab_stdin(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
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

pub(in crate::server) async fn post_tab_read(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::desktop::DesktopManager;
    use crate::phone_bridge::PhoneBridge;
    use crate::pty::PtyManager;
    use crate::reminders::ReminderStore;
    use crate::runner::{AgentRunner, BroadcastFn};
    use crate::server::health::HostHealthMonitor;
    use crate::server::info::ServerInfoProbeCache;
    use crate::server::routes::post_tab_messages;
    use crate::server::TabArtifactsCache;
    use crate::sys::util::TempDirGuard;
    use crate::update::UpdateManager;
    use axum::body::to_bytes;
    use axum::http::HeaderValue;
    use serde_json::json;
    use std::collections::{HashMap, HashSet};
    use std::sync::Mutex;

    #[tokio::test]
    async fn patch_tab_queue_item_updates_in_place_validates_and_broadcasts() {
        let tmp = TempDirGuard::new("agentsterm-patch-queue-http-test");
        let store = StateStore::open_in(tmp.0.clone());
        let phone_bridge = PhoneBridge::new();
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
            reminders: ReminderStore::load_in(tmp.0.clone(), &HashSet::new()),
            phone_bridge,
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
        let shell_tab = store
            .create_tab(
                "shell",
                None,
                None,
                None,
                None,
                None,
                Some(ShellMode::Command),
            )
            .unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(
            axum::http::header::CONTENT_TYPE,
            HeaderValue::from_static("application/json"),
        );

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
        let a1_id = match parsed1 {
            crate::protocol::SendMessageResponse::Immediate {
                assistant_message, ..
            } => assistant_message.id,
            other => panic!("expected immediate turn, got {other:?}"),
        };

        let (_, q1) = store
            .enqueue_message(&tab.id, "first queued", None, &[], &[], None, None)
            .unwrap();
        let (_, q2) = store
            .enqueue_message(&tab.id, "second queued", None, &[], &[], None, None)
            .unwrap();
        let (_, sq1) = store
            .enqueue_message(&shell_tab.id, "echo one", None, &[], &[], None, None)
            .unwrap();

        let empty_resp = patch_tab_queue_item(
            State(state.clone()),
            headers.clone(),
            AxumPath((tab.id.clone(), q1.id.clone())),
            serde_json::to_vec(&json!({ "text": "   " }))
                .unwrap()
                .into(),
        )
        .await;
        assert_eq!(empty_resp.status(), StatusCode::BAD_REQUEST);

        let missing_tab = patch_tab_queue_item(
            State(state.clone()),
            headers.clone(),
            AxumPath(("tab_missing".to_string(), q1.id.clone())),
            serde_json::to_vec(&json!({ "text": "updated" }))
                .unwrap()
                .into(),
        )
        .await;
        assert_eq!(missing_tab.status(), StatusCode::NOT_FOUND);

        let missing_item = patch_tab_queue_item(
            State(state.clone()),
            headers.clone(),
            AxumPath((tab.id.clone(), "q_missing".to_string())),
            serde_json::to_vec(&json!({ "text": "updated" }))
                .unwrap()
                .into(),
        )
        .await;
        assert_eq!(missing_item.status(), StatusCode::NOT_FOUND);

        events.lock().unwrap().clear();

        let ok_resp = patch_tab_queue_item(
            State(state.clone()),
            headers.clone(),
            AxumPath((tab.id.clone(), q1.id.clone())),
            serde_json::to_vec(&json!({
                "text": "  updated queued prompt  ",
                "replyToMessageId": a1_id,
            }))
            .unwrap()
            .into(),
        )
        .await;
        assert_eq!(ok_resp.status(), StatusCode::OK);
        let body: QueueActionResponse =
            serde_json::from_slice(&to_bytes(ok_resp.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        assert!(body.ok);
        let updated_tab = body.tab.expect("updated tab");
        assert_eq!(updated_tab.queued_messages.len(), 2);
        assert_eq!(updated_tab.queued_messages[0].id, q1.id);
        assert_eq!(updated_tab.queued_messages[0].text, "updated queued prompt");
        assert_eq!(
            updated_tab.queued_messages[0]
                .reply_to
                .as_ref()
                .map(|r| r.message_id.as_str()),
            Some(a1_id.as_str())
        );
        assert_eq!(updated_tab.queued_messages[1].id, q2.id);

        let captured = events.lock().unwrap().clone();
        assert!(captured.iter().any(|ev| matches!(
            ev,
            WsServerEvent::TabUpdated { tab: t } if t.id == tab.id && t.queued_messages[0].text == "updated queued prompt"
        )));

        let shell_bad_reply = patch_tab_queue_item(
            State(state.clone()),
            headers.clone(),
            AxumPath((shell_tab.id.clone(), sq1.id.clone())),
            serde_json::to_vec(&json!({
                "text": "echo two",
                "replyToMessageId": a1_id,
            }))
            .unwrap()
            .into(),
        )
        .await;
        assert_eq!(shell_bad_reply.status(), StatusCode::BAD_REQUEST);

        let shell_ok = patch_tab_queue_item(
            State(state.clone()),
            headers,
            AxumPath((shell_tab.id.clone(), sq1.id.clone())),
            serde_json::to_vec(&json!({ "text": "echo two" }))
                .unwrap()
                .into(),
        )
        .await;
        assert_eq!(shell_ok.status(), StatusCode::OK);
        assert_eq!(
            store.get_tab(&shell_tab.id).unwrap().queued_messages[0].text,
            "echo two"
        );
    }

    #[tokio::test]
    async fn post_tabs_checkout_failure_discards_tab_without_ghost_closed_entry() {
        let tmp = TempDirGuard::new("agentsterm-post-tabs-discard-test");
        let store = StateStore::open_in(tmp.0.clone());
        let phone_bridge = PhoneBridge::new();
        let (_ws_shutdown_tx, ws_shutdown_rx) = tokio::sync::watch::channel(false);
        let (restart_tx, _restart_rx) = tokio::sync::oneshot::channel();
        let runner = AgentRunner::new(store.clone(), Arc::new(|_| {}));
        let update_manager = UpdateManager::new(
            "127.0.0.1".to_string(),
            7501,
            None,
            runner.clone(),
            Arc::new(|_| {}),
            restart_tx,
        );
        let state = Arc::new(AppState {
            host: "127.0.0.1".to_string(),
            token_hash: None,
            store: store.clone(),
            reminders: ReminderStore::load_in(tmp.0.clone(), &HashSet::new()),
            phone_bridge,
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

        let initial = store
            .create_tab("claude", None, None, None, None, None, None)
            .unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(
            axum::http::header::CONTENT_TYPE,
            HeaderValue::from_static("application/json"),
        );

        let resp = post_tabs(
            State(state),
            headers,
            serde_json::to_vec(&json!({
                "agent": "claude",
                "attachedNotes": [{
                    "id": "../bad-id",
                    "title": "Invalid Note",
                    "body": "",
                    "status": "active",
                    "pinned": false,
                    "tags": [],
                    "metadata": {},
                    "occurrenceCount": 0,
                    "createdAt": 1,
                    "updatedAt": 1,
                    "media": []
                }]
            }))
            .unwrap()
            .into(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);

        let listed = store.list_tabs();
        assert_eq!(listed.tabs.len(), 1);
        assert_eq!(listed.tabs[0].id, initial.id);
        assert_eq!(listed.active_tab_id.as_deref(), Some(initial.id.as_str()));
        assert!(listed.closed_tabs.is_empty());
    }
}
