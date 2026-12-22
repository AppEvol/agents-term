//! REST handlers for notes and reminders (one record type, `ReminderNote`), their media, and
//! attaching notes to tabs. Storage is in `crate::reminders`.

use axum::extract::{Path as AxumPath, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use serde::Deserialize;
use std::collections::HashSet;
use std::str::FromStr;
use std::sync::Arc;

use crate::content::artifacts::artifact_filename;
use crate::protocol::{
    AckReminderHandoffRequest, AckReminderRequest, AttachReminderHtmlArtifactRequest,
    AttachTabNotesRequest, CheckConflictsRequest, CheckConflictsResponse, CreateReminderRequest,
    DeleteReminderResponse, ErrorResponse, NoteMediaKind, NoteStatus, OkResponse,
    ReminderMediaResponse, ReminderNote, RemindersResponse, SingleReminderResponse,
    TabNotesMutationResponse, UpcomingRemindersResponse, UpdateReminderRequest, WsServerEvent,
};
use crate::reminders::media::{
    copy_tab_artifact_in, delete_media_file_in, read_media_in, save_html_in, save_image_in,
    stage_media_in, MediaError, MAX_MEDIA_PER_NOTE, MAX_NOTE_HTML_BYTES, MAX_NOTE_IMAGE_BYTES,
};
use crate::reminders::schedule::{DEFAULT_CONFLICT_HORIZON_DAYS, MAX_CONFLICT_HORIZON_DAYS};
use crate::reminders::{ReminderStore, ReminderStoreError};
use crate::sys::config::tab_artifacts_dir;
use crate::sys::log::log_warn;
use crate::sys::util::now_ms;

use super::super::auth::{error_status, json_status, parse_optional_json, parse_required_json};
use super::super::AppState;

const MS_PER_DAY: i64 = 86_400_000;
const TAB_ID_HEADER: &str = "x-agentsterm-tab-id";
const FILENAME_HEADER: &str = "x-filename";
const PHONE_NOTES_RPC_TIMEOUT_MS: u64 = 5_000;

/// Fetches the connected phone's permanent notes snapshot over WebSocket and merges it with
/// the host's temporary checked-out/pending-handoff store. Falls back to host-only checkouts
/// with `phone_offline = true` when no phone is connected.
pub(super) async fn resolve_all_notes(st: &AppState) -> (Vec<ReminderNote>, bool) {
    match st
        .phone_bridge
        .request_phone_notes(PHONE_NOTES_RPC_TIMEOUT_MS)
        .await
    {
        Ok(phone_notes) => (st.reminders.merge_with_phone_notes(phone_notes), false),
        Err(_) => (st.reminders.list(), true),
    }
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(in crate::server) struct RemindersListQuery {
    #[serde(default)]
    status: Option<String>,
    #[serde(default)]
    tag: Option<String>,
    #[serde(default)]
    q: Option<String>,
    #[serde(default)]
    scheduled_only: Option<bool>,
    #[serde(default)]
    notes_only: Option<bool>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(in crate::server) struct UpcomingQuery {
    #[serde(default)]
    from: Option<i64>,
    #[serde(default)]
    to: Option<i64>,
    #[serde(default)]
    days: Option<u32>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(in crate::server) struct ActorTabQuery {
    #[serde(default)]
    actor_tab_id: Option<String>,
}

fn header_trimmed(headers: &HeaderMap, name: &str) -> Option<String> {
    headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

fn resolve_actor_tab(headers: &HeaderMap, query_actor: Option<&str>) -> Option<String> {
    query_actor
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| header_trimmed(headers, TAB_ID_HEADER))
}

pub(super) fn reminder_error_response(err: ReminderStoreError) -> Response {
    match err {
        ReminderStoreError::NotFound(msg) => error_status(StatusCode::NOT_FOUND, msg),
        ReminderStoreError::InvalidInput(msg) => error_status(StatusCode::BAD_REQUEST, msg),
        ReminderStoreError::NoteLocked {
            note_id,
            owner_tab_id,
        } => json_status(
            StatusCode::CONFLICT,
            ErrorResponse::with_code(
                format!("Note {note_id} is currently locked by tab {owner_tab_id}"),
                "note_locked",
            ),
        ),
        ReminderStoreError::NoteNotAttached { note_id, tab_id } => json_status(
            StatusCode::CONFLICT,
            ErrorResponse::with_code(
                format!("Note {note_id} is not attached to tab {tab_id}; attach it before editing"),
                "note_not_attached",
            ),
        ),
        ReminderStoreError::LimitReached(msg) => json_status(
            StatusCode::CONFLICT,
            ErrorResponse::with_code(msg, "reminder_limit_reached"),
        ),
        ReminderStoreError::ScheduleConflict(conflicts) => json_status(
            StatusCode::CONFLICT,
            ErrorResponse::with_code(
                format!(
                    "Schedule conflicts with {} existing reminder(s)",
                    conflicts.len()
                ),
                "schedule_conflict",
            ),
        ),
        ReminderStoreError::Io(reason) => {
            log_warn(&format!("Reminder store persistence error: {reason}"));
            error_status(
                StatusCode::INTERNAL_SERVER_ERROR,
                "Failed to persist reminder data",
            )
        }
    }
}

fn media_error_response(err: MediaError, is_html: bool) -> Response {
    match err {
        MediaError::Empty => error_status(StatusCode::BAD_REQUEST, "Media payload cannot be empty"),
        MediaError::TooLarge => {
            let limit_mb = if is_html {
                MAX_NOTE_HTML_BYTES / (1024 * 1024)
            } else {
                MAX_NOTE_IMAGE_BYTES / (1024 * 1024)
            };
            error_status(
                StatusCode::PAYLOAD_TOO_LARGE,
                format!("Media payload exceeds the {limit_mb} MB limit"),
            )
        }
        MediaError::UnsupportedType => error_status(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "Unsupported image format. Use PNG, JPEG, GIF, WebP or BMP.",
        ),
        MediaError::InvalidUtf8 => error_status(
            StatusCode::BAD_REQUEST,
            "HTML artifact payload must be valid UTF-8",
        ),
        MediaError::NotFound => error_status(StatusCode::NOT_FOUND, "Media or artifact not found"),
        MediaError::InvalidSource => {
            error_status(StatusCode::BAD_REQUEST, "Invalid source tab or artifact ID")
        }
        MediaError::Io(reason) => {
            log_warn(&format!("Failed storing reminder media: {reason}"));
            error_status(
                StatusCode::INTERNAL_SERVER_ERROR,
                "The VM could not store the reminder media",
            )
        }
    }
}

pub(super) fn dedup_note_ids(raw: &[String]) -> Vec<String> {
    let mut seen = HashSet::with_capacity(raw.len());
    let mut out = Vec::with_capacity(raw.len());
    for item in raw {
        let trimmed = item.trim();
        if !trimmed.is_empty() && seen.insert(trimmed.to_string()) {
            out.push(trimmed.to_string());
        }
    }
    out
}

pub(in crate::server) async fn get_reminders(
    State(st): State<Arc<AppState>>,
    Query(query): Query<RemindersListQuery>,
) -> Response {
    let status_filter = match query
        .status
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw) => match NoteStatus::from_str(raw) {
            Ok(s) => Some(s),
            Err(err) => return error_status(StatusCode::BAD_REQUEST, err.to_string()),
        },
        None => None,
    };
    let tag_filter = query
        .tag
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase);
    let q_filter = query
        .q
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase);
    let scheduled_only = query.scheduled_only.unwrap_or(false);
    let notes_only = query.notes_only.unwrap_or(false);

    let (mut reminders, phone_offline) = resolve_all_notes(&st).await;
    reminders.retain(|note| {
        if let Some(status) = status_filter {
            if note.status != status {
                return false;
            }
        }
        if scheduled_only && note.schedule.is_none() {
            return false;
        }
        if notes_only && note.schedule.is_some() {
            return false;
        }
        if let Some(ref tag) = tag_filter {
            if !note.tags.iter().any(|t| t.eq_ignore_ascii_case(tag)) {
                return false;
            }
        }
        if let Some(ref needle) = q_filter {
            let in_title = note.title.to_ascii_lowercase().contains(needle);
            let in_body = note.body.to_ascii_lowercase().contains(needle);
            let in_loc = note
                .location
                .as_deref()
                .is_some_and(|l| l.to_ascii_lowercase().contains(needle));
            let in_tags = note
                .tags
                .iter()
                .any(|t| t.to_ascii_lowercase().contains(needle));
            if !in_title && !in_body && !in_loc && !in_tags {
                return false;
            }
        }
        true
    });

    json_status(
        StatusCode::OK,
        RemindersResponse {
            reminders,
            phone_offline,
        },
    )
}

pub(in crate::server) async fn post_reminders(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let req: CreateReminderRequest = match parse_required_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };

    let external_notes = if req.schedule.is_some() && req.check_conflicts.unwrap_or(true) {
        let (all, phone_offline) = resolve_all_notes(&st).await;
        (!phone_offline).then_some(all)
    } else {
        None
    };

    let (reminder, conflicts) = {
        let _ws_guard = st.store.lock_workspace_publish();
        let auto_lock_tab_id = req
            .source_tab_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .and_then(|tid| st.store.get_tab(tid))
            .filter(|tab| !tab.is_shell())
            .map(|tab| tab.id);

        let (reminder, conflicts) = match st.reminders.create_with_external_notes(
            req,
            auto_lock_tab_id.as_deref(),
            external_notes.as_deref(),
        ) {
            Ok(pair) => pair,
            Err(err) => return reminder_error_response(err),
        };

        let updated_tab = auto_lock_tab_id.as_deref().and_then(|tid| {
            st.store
                .attach_notes_to_tab(tid, std::slice::from_ref(&reminder.id))
        });

        st.broadcast_event(&WsServerEvent::ReminderCreated {
            reminder: reminder.clone(),
        });
        if let Some(tab) = updated_tab {
            st.broadcast_event(&WsServerEvent::TabUpdated { tab });
        }
        (reminder, conflicts)
    };

    json_status(
        StatusCode::OK,
        SingleReminderResponse {
            reminder,
            conflicts,
        },
    )
}

pub(in crate::server) async fn get_reminders_upcoming(
    State(st): State<Arc<AppState>>,
    Query(query): Query<UpcomingQuery>,
) -> Response {
    let from_ms = query.from.unwrap_or_else(now_ms);
    let max_span_ms = i64::from(MAX_CONFLICT_HORIZON_DAYS) * MS_PER_DAY;
    let to_ms = match query.to {
        Some(to) => {
            if to < from_ms {
                return error_status(
                    StatusCode::BAD_REQUEST,
                    "Query parameter 'to' must be >= 'from'",
                );
            }
            if to.saturating_sub(from_ms) > max_span_ms {
                return error_status(
                    StatusCode::BAD_REQUEST,
                    format!("Query window cannot exceed {MAX_CONFLICT_HORIZON_DAYS} days"),
                );
            }
            to
        }
        None => {
            let days = query.days.unwrap_or(DEFAULT_CONFLICT_HORIZON_DAYS);
            if !(1..=MAX_CONFLICT_HORIZON_DAYS).contains(&days) {
                return error_status(
                    StatusCode::BAD_REQUEST,
                    format!("days must be between 1 and {MAX_CONFLICT_HORIZON_DAYS}"),
                );
            }
            from_ms.saturating_add(i64::from(days) * MS_PER_DAY)
        }
    };

    let (all_notes, phone_offline) = resolve_all_notes(&st).await;
    match ReminderStore::upcoming_for_notes(&all_notes, from_ms, to_ms) {
        Ok(occurrences) => json_status(
            StatusCode::OK,
            UpcomingRemindersResponse {
                from_ms,
                to_ms,
                occurrences,
                phone_offline,
            },
        ),
        Err(err) => reminder_error_response(err),
    }
}

pub(in crate::server) async fn post_reminders_conflicts(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let req: CheckConflictsRequest = match parse_required_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let (all_notes, phone_offline) = resolve_all_notes(&st).await;
    match ReminderStore::check_conflicts_against(&req, &all_notes) {
        Ok(conflicts) => json_status(
            StatusCode::OK,
            CheckConflictsResponse {
                conflicts,
                phone_offline,
            },
        ),
        Err(err) => reminder_error_response(err),
    }
}

pub(in crate::server) async fn get_reminder(
    State(st): State<Arc<AppState>>,
    AxumPath(note_id): AxumPath<String>,
) -> Response {
    if let Some(reminder) = st.reminders.get(&note_id) {
        return json_status(
            StatusCode::OK,
            SingleReminderResponse {
                reminder,
                conflicts: Vec::new(),
            },
        );
    }
    let (all_notes, _) = resolve_all_notes(&st).await;
    match all_notes.into_iter().find(|n| n.id == note_id) {
        Some(reminder) => json_status(
            StatusCode::OK,
            SingleReminderResponse {
                reminder,
                conflicts: Vec::new(),
            },
        ),
        None => error_status(StatusCode::NOT_FOUND, "Reminder note not found"),
    }
}

fn patch_needs_conflict_notes(
    existing: Option<&ReminderNote>,
    req: &UpdateReminderRequest,
) -> bool {
    let Some(note) = existing else {
        return false;
    };
    let will_be_active = req.status.unwrap_or(note.status) == NoteStatus::Active;
    let will_have_schedule = match &req.schedule {
        crate::protocol::PatchOption::Absent => note.schedule.is_some(),
        crate::protocol::PatchOption::Null => false,
        crate::protocol::PatchOption::Value(_) => true,
    };
    let reactivated = req.status == Some(NoteStatus::Active) && note.status != NoteStatus::Active;
    let schedule_relevant = reactivated
        || !matches!(req.duration_minutes, crate::protocol::PatchOption::Absent)
        || matches!(req.schedule, crate::protocol::PatchOption::Value(_));
    will_be_active && will_have_schedule && req.check_conflicts.unwrap_or(schedule_relevant)
}

pub(in crate::server) async fn patch_reminder(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(note_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    let mut req: UpdateReminderRequest = match parse_required_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    if req
        .actor_tab_id
        .as_deref()
        .map(str::trim)
        .unwrap_or("")
        .is_empty()
    {
        req.actor_tab_id = header_trimmed(&headers, TAB_ID_HEADER);
    }
    let existing = st.reminders.get(&note_id);
    let external_notes = if patch_needs_conflict_notes(existing.as_ref(), &req) {
        let (all, phone_offline) = resolve_all_notes(&st).await;
        (!phone_offline).then_some(all)
    } else {
        None
    };
    match st
        .reminders
        .update_with_external_notes(&note_id, req, external_notes.as_deref())
    {
        Ok((reminder, conflicts)) => {
            st.broadcast_event(&WsServerEvent::ReminderUpdated {
                reminder: reminder.clone(),
            });
            json_status(
                StatusCode::OK,
                SingleReminderResponse {
                    reminder,
                    conflicts,
                },
            )
        }
        Err(err) => reminder_error_response(err),
    }
}

pub(in crate::server) async fn delete_reminder(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(note_id): AxumPath<String>,
    Query(query): Query<ActorTabQuery>,
) -> Response {
    let actor = resolve_actor_tab(&headers, query.actor_tab_id.as_deref());
    let _ws_guard = st.store.lock_workspace_publish();
    let deleted = match st.reminders.delete(&note_id, actor.as_deref()) {
        Ok(note) => note,
        Err(err) => return reminder_error_response(err),
    };
    let updated_tab = deleted
        .locked_by_tab_id
        .as_deref()
        .and_then(|tid| st.store.detach_note_from_tab(tid, &note_id));

    st.broadcast_event(&WsServerEvent::ReminderDeleted {
        reminder_id: note_id.clone(),
    });
    if let Some(tab) = updated_tab {
        st.broadcast_event(&WsServerEvent::TabUpdated { tab });
    }
    json_status(
        StatusCode::OK,
        DeleteReminderResponse {
            ok: true,
            deleted_id: note_id,
        },
    )
}

pub(in crate::server) async fn post_reminder_ack(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(note_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    let req: AckReminderRequest = match parse_required_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    match st.reminders.ack(&note_id, req) {
        Ok(reminder) => {
            st.broadcast_event(&WsServerEvent::ReminderUpdated {
                reminder: reminder.clone(),
            });
            json_status(
                StatusCode::OK,
                SingleReminderResponse {
                    reminder,
                    conflicts: Vec::new(),
                },
            )
        }
        Err(err) => reminder_error_response(err),
    }
}

pub(in crate::server) async fn post_reminder_media_image(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(note_id): AxumPath<String>,
    Query(query): Query<ActorTabQuery>,
    body: axum::body::Bytes,
) -> Response {
    let actor = resolve_actor_tab(&headers, query.actor_tab_id.as_deref());
    let note = match st
        .reminders
        .validate_write_access(&note_id, actor.as_deref())
    {
        Ok(n) => n,
        Err(err) => return reminder_error_response(err),
    };
    if note.media.len() >= MAX_MEDIA_PER_NOTE {
        return reminder_error_response(ReminderStoreError::LimitReached(format!(
            "At most {MAX_MEDIA_PER_NOTE} media items are allowed per note"
        )));
    }

    let filename = header_trimmed(&headers, FILENAME_HEADER);
    let media_dir = st.reminders.media_dir().to_path_buf();
    let payload = body.to_vec();
    let saved = tokio::task::spawn_blocking(move || {
        save_image_in(&media_dir, &payload, filename.as_deref())
    })
    .await
    .unwrap_or_else(|e| Err(MediaError::Io(e.to_string())));

    let media = match saved {
        Ok(item) => item,
        Err(err) => return media_error_response(err, false),
    };

    match st
        .reminders
        .attach_media_item(&note_id, actor.as_deref(), media.clone())
    {
        Ok(reminder) => {
            st.broadcast_event(&WsServerEvent::ReminderUpdated {
                reminder: reminder.clone(),
            });
            json_status(StatusCode::OK, ReminderMediaResponse { reminder, media })
        }
        Err(err) => {
            let dir = st.reminders.media_dir().to_path_buf();
            let mid = media.id;
            let _ = tokio::task::spawn_blocking(move || delete_media_file_in(&dir, &mid)).await;
            reminder_error_response(err)
        }
    }
}

pub(in crate::server) async fn post_reminder_media_artifact(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(note_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    let req: AttachReminderHtmlArtifactRequest = match parse_required_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let actor = resolve_actor_tab(&headers, req.actor_tab_id.as_deref());
    let note = match st
        .reminders
        .validate_write_access(&note_id, actor.as_deref())
    {
        Ok(n) => n,
        Err(err) => return reminder_error_response(err),
    };
    if note.media.len() >= MAX_MEDIA_PER_NOTE {
        return reminder_error_response(ReminderStoreError::LimitReached(format!(
            "At most {MAX_MEDIA_PER_NOTE} media items are allowed per note"
        )));
    }

    let media_dir = st.reminders.media_dir().to_path_buf();
    let has_copy = req
        .artifact_id
        .as_deref()
        .is_some_and(|s| !s.trim().is_empty());
    let has_html = req.html.is_some();
    if has_copy == has_html {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Provide either (tabId + artifactId) or raw html, not both",
        );
    }

    let saved = if has_copy {
        let Some(src_tab) = req
            .tab_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
        else {
            return error_status(
                StatusCode::BAD_REQUEST,
                "Field 'tabId' is required when copying an existing tab artifact",
            );
        };
        let art_id = req.artifact_id.unwrap_or_default().trim().to_string();
        let Some(src_dir) = tab_artifacts_dir(&src_tab) else {
            return error_status(StatusCode::BAD_REQUEST, "Invalid source tab ID");
        };
        let title = req.title;
        tokio::task::spawn_blocking(move || {
            copy_tab_artifact_in(&media_dir, &src_dir, &art_id, title.as_deref())
        })
        .await
        .unwrap_or_else(|e| Err(MediaError::Io(e.to_string())))
    } else {
        let html_bytes = req.html.unwrap_or_default().into_bytes();
        let title = req.title;
        tokio::task::spawn_blocking(move || save_html_in(&media_dir, &html_bytes, title.as_deref()))
            .await
            .unwrap_or_else(|e| Err(MediaError::Io(e.to_string())))
    };

    let media = match saved {
        Ok(item) => item,
        Err(err) => return media_error_response(err, true),
    };

    match st
        .reminders
        .attach_media_item(&note_id, actor.as_deref(), media.clone())
    {
        Ok(reminder) => {
            st.broadcast_event(&WsServerEvent::ReminderUpdated {
                reminder: reminder.clone(),
            });
            json_status(StatusCode::OK, ReminderMediaResponse { reminder, media })
        }
        Err(err) => {
            let dir = st.reminders.media_dir().to_path_buf();
            let mid = media.id;
            let _ = tokio::task::spawn_blocking(move || delete_media_file_in(&dir, &mid)).await;
            reminder_error_response(err)
        }
    }
}

pub(in crate::server) async fn get_reminder_media(
    State(st): State<Arc<AppState>>,
    AxumPath((note_id, media_id)): AxumPath<(String, String)>,
) -> Response {
    let Some(note) = st.reminders.get(&note_id) else {
        return error_status(StatusCode::NOT_FOUND, "Reminder note not found");
    };
    let Some(item) = note.media.into_iter().find(|m| m.id == media_id) else {
        return error_status(StatusCode::NOT_FOUND, "Reminder media not found");
    };
    let media_dir = st.reminders.media_dir().to_path_buf();
    let item_for_read = item.clone();
    let bytes = tokio::task::spawn_blocking(move || read_media_in(&media_dir, &item_for_read))
        .await
        .ok()
        .flatten();
    let Some(bytes) = bytes else {
        return error_status(StatusCode::NOT_FOUND, "Reminder media file not found");
    };

    match item.kind {
        NoteMediaKind::HtmlArtifact => {
            let title = item
                .title
                .as_deref()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or("HTML Artifact");
            let filename = artifact_filename(title, &item.id);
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
                        "private, max-age=31536000, immutable".to_string(),
                    ),
                ],
                bytes,
            )
                .into_response()
        }
        NoteMediaKind::Image => (
            StatusCode::OK,
            [
                (axum::http::header::CONTENT_TYPE, item.mime_type),
                (
                    axum::http::header::X_CONTENT_TYPE_OPTIONS,
                    "nosniff".to_string(),
                ),
                (
                    axum::http::header::CACHE_CONTROL,
                    "private, max-age=31536000, immutable".to_string(),
                ),
            ],
            bytes,
        )
            .into_response(),
    }
}

pub(in crate::server) async fn delete_reminder_media(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((note_id, media_id)): AxumPath<(String, String)>,
    Query(query): Query<ActorTabQuery>,
) -> Response {
    let actor = resolve_actor_tab(&headers, query.actor_tab_id.as_deref());
    match st
        .reminders
        .remove_media_item(&note_id, &media_id, actor.as_deref())
    {
        Ok((reminder, _removed)) => {
            st.broadcast_event(&WsServerEvent::ReminderUpdated {
                reminder: reminder.clone(),
            });
            json_status(
                StatusCode::OK,
                SingleReminderResponse {
                    reminder,
                    conflicts: Vec::new(),
                },
            )
        }
        Err(err) => reminder_error_response(err),
    }
}

pub(in crate::server) async fn post_reminder_ack_handoff(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(note_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    let req: AckReminderHandoffRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    match st
        .reminders
        .ack_handoff(&note_id, req.updated_at, req.deleted)
    {
        Ok(_) => json_status(StatusCode::OK, OkResponse { ok: true }),
        Err(err) => reminder_error_response(err),
    }
}

pub(in crate::server) async fn put_reminder_media(
    State(st): State<Arc<AppState>>,
    AxumPath((note_id, media_id)): AxumPath<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
    if body.is_empty() {
        return error_status(StatusCode::BAD_REQUEST, "Media payload cannot be empty");
    }
    let Some(note) = st.reminders.get(&note_id) else {
        return error_status(StatusCode::NOT_FOUND, "Reminder note not found");
    };
    let Some(item) = note.media.into_iter().find(|m| m.id == media_id) else {
        return error_status(StatusCode::NOT_FOUND, "Reminder media not found");
    };
    let is_html = item.kind == NoteMediaKind::HtmlArtifact;
    let limit = if is_html {
        MAX_NOTE_HTML_BYTES
    } else {
        MAX_NOTE_IMAGE_BYTES
    };
    if body.len() > limit {
        return media_error_response(MediaError::TooLarge, is_html);
    }
    let media_dir = st.reminders.media_dir().to_path_buf();
    let payload = body.to_vec();
    let staged = tokio::task::spawn_blocking(move || stage_media_in(&media_dir, &item, &payload))
        .await
        .unwrap_or_else(|e| Err(MediaError::Io(e.to_string())));
    match staged {
        Ok(()) => json_status(StatusCode::OK, OkResponse { ok: true }),
        Err(err) => media_error_response(err, is_html),
    }
}

pub(in crate::server) async fn post_tab_notes(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    let req: AttachTabNotesRequest = match parse_required_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let note_ids = dedup_note_ids(&req.note_ids);
    if note_ids.is_empty() && req.notes.is_empty() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "noteIds or notes must not be empty",
        );
    }

    let (tab, reminders) = {
        let _ws_guard = st.store.lock_workspace_publish();
        let Some(existing) = st.store.get_tab(&tab_id) else {
            return error_status(StatusCode::NOT_FOUND, "Tab not found");
        };
        if existing.is_shell() {
            return error_status(StatusCode::BAD_REQUEST, "Shell tabs cannot attach notes");
        }
        let locked = match st
            .reminders
            .checkout_notes_for_tab(&tab_id, &req.notes, &note_ids)
        {
            Ok(notes) => notes,
            Err(err) => return reminder_error_response(err),
        };
        let attached_ids: Vec<String> = locked.iter().map(|n| n.id.clone()).collect();
        let Some(updated_tab) = st.store.attach_notes_to_tab(&tab_id, &attached_ids) else {
            let _ = st.reminders.unlock_all_for_tab(&tab_id);
            return error_status(StatusCode::NOT_FOUND, "Tab not found");
        };
        st.broadcast_event(&WsServerEvent::TabUpdated {
            tab: updated_tab.clone(),
        });
        for reminder in &locked {
            st.broadcast_event(&WsServerEvent::ReminderUpdated {
                reminder: reminder.clone(),
            });
        }
        (updated_tab, locked)
    };

    json_status(StatusCode::OK, TabNotesMutationResponse { tab, reminders })
}

pub(in crate::server) async fn delete_tab_note(
    State(st): State<Arc<AppState>>,
    AxumPath((tab_id, note_id)): AxumPath<(String, String)>,
) -> Response {
    let (tab, reminders) = {
        let _ws_guard = st.store.lock_workspace_publish();
        let Some(existing) = st.store.get_tab(&tab_id) else {
            return error_status(StatusCode::NOT_FOUND, "Tab not found");
        };
        let unlocked = match st.reminders.unlock_note_for_tab(&tab_id, &note_id) {
            Ok(opt) => opt,
            Err(err) => return reminder_error_response(err),
        };
        let updated_tab = st
            .store
            .detach_note_from_tab(&tab_id, &note_id)
            .unwrap_or(existing);

        st.broadcast_event(&WsServerEvent::TabUpdated {
            tab: updated_tab.clone(),
        });
        let reminders: Vec<_> = unlocked.into_iter().collect();
        for reminder in &reminders {
            st.broadcast_event(&WsServerEvent::ReminderUpdated {
                reminder: reminder.clone(),
            });
        }
        (updated_tab, reminders)
    };

    json_status(StatusCode::OK, TabNotesMutationResponse { tab, reminders })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::desktop::DesktopManager;
    use crate::phone_bridge::PhoneBridge;
    use crate::protocol::{PatchOption, ReminderSchedule, ScheduleRule};
    use crate::pty::PtyManager;
    use crate::runner::AgentRunner;
    use crate::server::health::HostHealthMonitor;
    use crate::server::info::ServerInfoProbeCache;
    use crate::server::TabArtifactsCache;
    use crate::store::StateStore;
    use crate::sys::util::TempDirGuard;
    use crate::update::UpdateManager;
    use axum::body::to_bytes;
    use std::collections::HashMap;
    use std::sync::Mutex;

    fn sample_schedule() -> ReminderSchedule {
        ReminderSchedule {
            timezone: "UTC".to_string(),
            rules: vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["09:00".to_string()],
            }],
            start_date: None,
            end_date: None,
            max_occurrences: None,
            exclude_dates: Vec::new(),
        }
    }

    fn base_patch() -> UpdateReminderRequest {
        UpdateReminderRequest {
            title: None,
            body: None,
            status: None,
            pinned: None,
            tags: None,
            location: PatchOption::Absent,
            duration_minutes: PatchOption::Absent,
            metadata: None,
            schedule: PatchOption::Absent,
            alert: None,
            actor_tab_id: None,
            check_conflicts: None,
            strict_conflicts: None,
            buffer_minutes: None,
        }
    }

    fn test_state(tmp: &std::path::Path) -> Arc<AppState> {
        let store = StateStore::open_in(tmp.to_path_buf());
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
        Arc::new(AppState {
            host: "127.0.0.1".to_string(),
            token_hash: None,
            store,
            reminders: ReminderStore::load_in(tmp.join("reminders"), &HashSet::new()),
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
        })
    }

    #[test]
    fn patch_needs_conflict_notes_skips_non_schedule_edits() {
        let tmp = TempDirGuard::new("agentsterm-patch-conflicts");
        let reminders = ReminderStore::load_in(tmp.join("reminders"), &HashSet::new());
        let (scheduled, _) = reminders
            .create(
                CreateReminderRequest {
                    title: "Standup".to_string(),
                    body: None,
                    tags: None,
                    pinned: None,
                    location: None,
                    duration_minutes: Some(30),
                    metadata: None,
                    schedule: Some(sample_schedule()),
                    alert: None,
                    source_tab_id: None,
                    source_message_id: None,
                    check_conflicts: Some(false),
                    strict_conflicts: None,
                    buffer_minutes: None,
                },
                None,
            )
            .unwrap();

        let mut title_only = base_patch();
        title_only.title = Some("Renamed".to_string());
        assert!(!patch_needs_conflict_notes(Some(&scheduled), &title_only));
        assert!(!patch_needs_conflict_notes(None, &title_only));

        let mut force_on = title_only.clone();
        force_on.check_conflicts = Some(true);
        assert!(patch_needs_conflict_notes(Some(&scheduled), &force_on));

        let mut sched_edit = base_patch();
        sched_edit.schedule = PatchOption::Value(sample_schedule());
        assert!(patch_needs_conflict_notes(Some(&scheduled), &sched_edit));

        let mut sched_off = sched_edit.clone();
        sched_off.check_conflicts = Some(false);
        assert!(!patch_needs_conflict_notes(Some(&scheduled), &sched_off));

        let mut dur_edit = base_patch();
        dur_edit.duration_minutes = PatchOption::Value(45);
        assert!(patch_needs_conflict_notes(Some(&scheduled), &dur_edit));

        let mut completed = scheduled;
        completed.status = NoteStatus::Completed;
        let mut reactivate = base_patch();
        reactivate.status = Some(NoteStatus::Active);
        assert!(patch_needs_conflict_notes(Some(&completed), &reactivate));
    }

    #[tokio::test]
    async fn put_reminder_media_reports_html_and_image_size_limits() {
        let tmp = TempDirGuard::new("agentsterm-put-media-limit");
        let state = test_state(tmp.as_path());
        let (note, _) = state
            .reminders
            .create(
                CreateReminderRequest {
                    title: "Media note".to_string(),
                    body: None,
                    tags: None,
                    pinned: None,
                    location: None,
                    duration_minutes: None,
                    metadata: None,
                    schedule: None,
                    alert: None,
                    source_tab_id: None,
                    source_message_id: None,
                    check_conflicts: None,
                    strict_conflicts: None,
                    buffer_minutes: None,
                },
                None,
            )
            .unwrap();
        let html_item = save_html_in(
            state.reminders.media_dir(),
            b"<html><body>ok</body></html>",
            Some("Report"),
        )
        .unwrap();
        let img_item = save_image_in(
            state.reminders.media_dir(),
            b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDRtest",
            Some("pic.png"),
        )
        .unwrap();
        state
            .reminders
            .attach_media_item(&note.id, None, html_item.clone())
            .unwrap();
        state
            .reminders
            .attach_media_item(&note.id, None, img_item.clone())
            .unwrap();

        for size in [MAX_NOTE_HTML_BYTES + 1, MAX_NOTE_IMAGE_BYTES + 1] {
            let resp = put_reminder_media(
                State(state.clone()),
                AxumPath((note.id.clone(), html_item.id.clone())),
                vec![b'a'; size].into(),
            )
            .await;
            assert_eq!(resp.status(), StatusCode::PAYLOAD_TOO_LARGE);
            let body = String::from_utf8(
                to_bytes(resp.into_body(), 1024 * 1024)
                    .await
                    .unwrap()
                    .to_vec(),
            )
            .unwrap();
            assert!(body.contains("2 MB"), "expected 2 MB limit in {body}");
        }

        let resp = put_reminder_media(
            State(state),
            AxumPath((note.id, img_item.id)),
            vec![0u8; MAX_NOTE_IMAGE_BYTES + 1].into(),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::PAYLOAD_TOO_LARGE);
        let body = String::from_utf8(
            to_bytes(resp.into_body(), 1024 * 1024)
                .await
                .unwrap()
                .to_vec(),
        )
        .unwrap();
        assert!(body.contains("8 MB"), "expected 8 MB limit in {body}");
    }
}
