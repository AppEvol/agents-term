use axum::extract::{Extension, Path as AxumPath, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use serde::Deserialize;
use std::sync::Arc;

use crate::content::attachments::{
    read_attachment_async, referenced_attachment_ids, stage_attachment_async, StageError,
    MAX_ATTACHMENT_BYTES, MAX_UNSTAGED_ATTACHMENTS_PER_TAB,
};
use crate::protocol::{
    normalize_client_mutation_id, SendMessageRequest, SingleMessageResponse, TabMessagesResponse,
    ToolCallResponse, UpdateMessageRequest, UploadAttachmentResponse,
};
use crate::sys::log::{log_info_fields, log_warn, LogValue};

use super::super::auth::{error_status, json_status, parse_optional_json};
use super::super::{AppState, RequestId};
use super::{enqueue_error_response, message_attachments, message_reply_to, message_skills};

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(in crate::server) struct TabMessagesQuery {
    #[serde(default)]
    after_seq: Option<u64>,
    #[serde(default)]
    before: Option<String>,
    #[serde(default)]
    limit: Option<usize>,
}

pub(in crate::server) async fn get_tab_messages(
    State(st): State<Arc<AppState>>,
    AxumPath(tab_id): AxumPath<String>,
    Query(query): Query<TabMessagesQuery>,
) -> Response {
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
            pinned_messages: snap.pinned_messages,
            has_more: snap.page.has_more,
            total_count: snap.page.total_count,
            incremental: snap.page.incremental,
            seq: snap.seq,
            stream_epoch: snap.stream_epoch,
            prev_message_id: snap.page.prev_message_id,
        },
    )
}

pub(in crate::server) async fn patch_tab_message(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, message_id)): AxumPath<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let req: UpdateMessageRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let Some(pinned) = req.pinned else {
        return error_status(StatusCode::BAD_REQUEST, "No message fields to update");
    };
    let Some(updated) = st.runner.set_message_pinned(&tab_id, &message_id, pinned) else {
        return error_status(StatusCode::NOT_FOUND, "Message not found");
    };
    json_status(StatusCode::OK, SingleMessageResponse { message: updated })
}

pub(in crate::server) async fn get_tab_message_tool_call(
    State(st): State<Arc<AppState>>,
    AxumPath((tab_id, message_id, tool_id)): AxumPath<(String, String, String)>,
) -> Response {
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let Some(tool_call) = st.store.get_tool_call(&tab_id, &message_id, &tool_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tool call not found");
    };
    json_status(StatusCode::OK, ToolCallResponse { tool_call })
}

pub(in crate::server) async fn post_tab_messages(
    State(st): State<Arc<AppState>>,
    req_id: Option<Extension<RequestId>>,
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
    let reply_to = match message_reply_to(&st.store, &tab, req.reply_to_message_id.as_deref()) {
        Ok(found) => found,
        Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
    };
    if text.is_empty() && attachments.is_empty() {
        return error_status(StatusCode::BAD_REQUEST, "Message text cannot be empty");
    }
    match st.runner.submit_message(
        &tab,
        text,
        req.override_permission_mode,
        &attachments,
        &skills,
        reply_to.as_ref(),
        client_mutation_id.as_deref(),
    ) {
        Ok(result) => {
            let cid = req_id.as_ref().map_or("", |Extension(r)| r.0.as_str());
            let queued = matches!(result, crate::protocol::SendMessageResponse::Queued { .. });
            log_info_fields(
                "message submitted",
                &[
                    ("req_id", LogValue::from(cid)),
                    ("tab_id", LogValue::from(tab_id.as_str())),
                    ("queued", LogValue::from(queued)),
                ],
            );
            json_status(StatusCode::OK, result)
        }
        Err(err) => enqueue_error_response(err),
    }
}

pub(in crate::server) async fn post_tab_attachment(
    State(st): State<Arc<AppState>>,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if tab.is_shell() {
        return error_status(StatusCode::BAD_REQUEST, "Shell tabs cannot receive images");
    }
    let referenced = referenced_attachment_ids(&tab, &st.store.get_messages(&tab_id));
    match stage_attachment_async(tab_id, body, referenced).await {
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

pub(in crate::server) async fn get_tab_attachment(
    AxumPath((tab_id, attachment_id)): AxumPath<(String, String)>,
) -> Response {
    match read_attachment_async(tab_id, attachment_id).await {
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
