//! REST handlers for a tab's messages, tool call details, attachments and inline images. Queue,
//! interrupt and stdin handlers are in `tabs.rs`.

use axum::body::{Body, Bytes};
use axum::extract::{Extension, Path as AxumPath, Query, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use futures_util::stream;
use serde::Deserialize;
use std::sync::Arc;
use tokio::io::AsyncReadExt;

use crate::content::attachments::{
    open_attachment_async, referenced_attachment_ids, remove_attachment_files_async,
    stage_attachment_stream_async, StageError, MAX_ATTACHMENT_BYTES,
    MAX_UNSTAGED_ATTACHMENTS_PER_TAB,
};
use crate::content::inline_images::{
    read_inline_image_async, InlineImageError, InlineImageOutcome, MAX_INLINE_IMAGE_BYTES,
};
use crate::content::replies::normalize_reply_to_message_id;
use crate::protocol::{
    normalize_client_mutation_id, EditMessageRequest, SendMessageRequest, SingleMessageResponse,
    TabMessagesResponse, ToolCallResponse, UpdateMessageRequest, UploadAttachmentResponse,
};
use crate::runner::EditMessageInput;
use crate::store::TruncateMessagesError;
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

pub(in crate::server) async fn post_tab_message_edit(
    State(st): State<Arc<AppState>>,
    req_id: Option<Extension<RequestId>>,
    headers: HeaderMap,
    AxumPath((tab_id, message_id)): AxumPath<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if tab.is_shell() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Editing messages is not supported in shell tabs",
        );
    }
    let req: EditMessageRequest = match parse_optional_json(&headers, &body) {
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
    let reply_to_message_id =
        match normalize_reply_to_message_id(req.reply_to_message_id.as_deref()) {
            Ok(id) => id,
            Err(reason) => return error_status(StatusCode::BAD_REQUEST, reason),
        };
    if text.is_empty() && attachments.is_empty() {
        return error_status(StatusCode::BAD_REQUEST, "Message text cannot be empty");
    }
    match st.runner.edit_message_and_restart(EditMessageInput {
        tab_id: &tab_id,
        message_id: &message_id,
        text,
        override_permission_mode: req.override_permission_mode,
        attachments: &attachments,
        skills: &skills,
        reply_to_message_id: reply_to_message_id.as_deref(),
        client_mutation_id: client_mutation_id.as_deref(),
    }) {
        Ok((result, orphan_queued_attachments)) => {
            if !orphan_queued_attachments.is_empty() {
                remove_attachment_files_async(tab_id.clone(), orphan_queued_attachments).await;
            }
            let cid = req_id.as_ref().map_or("", |Extension(r)| r.0.as_str());
            log_info_fields(
                "message edited and conversation restarted",
                &[
                    ("req_id", LogValue::from(cid)),
                    ("tab_id", LogValue::from(tab_id.as_str())),
                    ("from_message_id", LogValue::from(message_id.as_str())),
                ],
            );
            json_status(StatusCode::OK, result)
        }
        Err(TruncateMessagesError::TabNotFound) => {
            error_status(StatusCode::NOT_FOUND, "Tab not found")
        }
        Err(TruncateMessagesError::MessageNotFound) => {
            error_status(StatusCode::NOT_FOUND, "Message not found")
        }
        Err(
            err @ (TruncateMessagesError::ShellNotSupported
            | TruncateMessagesError::NotUserMessage
            | TruncateMessagesError::InvalidReplyTarget),
        ) => error_status(StatusCode::BAD_REQUEST, err.to_string()),
    }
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

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(in crate::server) struct UploadAttachmentQuery {
    #[serde(default)]
    pub(in crate::server) filename: Option<String>,
}

const ATTACHMENT_STREAM_CHUNK_BYTES: usize = 64 * 1024;

pub(in crate::server) async fn post_tab_attachment(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    Query(query): Query<UploadAttachmentQuery>,
    body: Body,
) -> Response {
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if tab.is_shell() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Shell tabs cannot receive attachments",
        );
    }
    let declared_len = headers
        .get(axum::http::header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<u64>().ok());
    if declared_len.is_some_and(|len| len > MAX_ATTACHMENT_BYTES as u64) {
        return error_status(
            StatusCode::PAYLOAD_TOO_LARGE,
            format!(
                "Files can be at most {} MB",
                MAX_ATTACHMENT_BYTES / (1024 * 1024)
            ),
        );
    }
    let content_type = headers
        .get(axum::http::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);
    let referenced = referenced_attachment_ids(&tab, &st.store.get_messages(&tab_id));
    match stage_attachment_stream_async(tab_id, body, query.filename, content_type, referenced)
        .await
    {
        Ok(attachment) => json_status(StatusCode::OK, UploadAttachmentResponse { attachment }),
        Err(StageError::Empty) => error_status(StatusCode::BAD_REQUEST, "The file is empty"),
        Err(StageError::TooLarge) => error_status(
            StatusCode::PAYLOAD_TOO_LARGE,
            format!(
                "Files can be at most {} MB",
                MAX_ATTACHMENT_BYTES / (1024 * 1024)
            ),
        ),
        Err(StageError::TooManyStaged) => error_status(
            StatusCode::CONFLICT,
            format!(
                "This tab already has {MAX_UNSTAGED_ATTACHMENTS_PER_TAB} unsent attachments. Send or clear them before attaching more."
            ),
        ),
        Err(StageError::Io(reason)) => {
            log_warn(&format!("Failed to store an attachment: {reason}"));
            error_status(
                StatusCode::INTERNAL_SERVER_ERROR,
                "The VM could not store the attachment",
            )
        }
    }
}

pub(in crate::server) async fn get_tab_attachment(
    AxumPath((tab_id, attachment_id)): AxumPath<(String, String)>,
) -> Response {
    match open_attachment_async(tab_id, attachment_id).await {
        Some(att) => {
            let mut resp_headers = HeaderMap::new();
            if let Ok(ct) = HeaderValue::from_str(&att.mime_type) {
                resp_headers.insert(axum::http::header::CONTENT_TYPE, ct);
            }
            if let Ok(cl) = HeaderValue::from_str(&att.len.to_string()) {
                resp_headers.insert(axum::http::header::CONTENT_LENGTH, cl);
            }
            // An attachment never changes once stored, so the app may keep it.
            resp_headers.insert(
                axum::http::header::CACHE_CONTROL,
                HeaderValue::from_static("private, max-age=31536000, immutable"),
            );
            resp_headers.insert(
                axum::http::header::X_CONTENT_TYPE_OPTIONS,
                HeaderValue::from_static("nosniff"),
            );
            if !att.is_image {
                let safe_name: String = att
                    .name
                    .chars()
                    .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'))
                    .collect();
                let header_name = if safe_name.is_empty() {
                    "attachment".to_string()
                } else {
                    safe_name
                };
                if let Ok(cd) =
                    HeaderValue::from_str(&format!("attachment; filename=\"{header_name}\""))
                {
                    resp_headers.insert(axum::http::header::CONTENT_DISPOSITION, cd);
                }
            }
            let file = tokio::fs::File::from_std(att.file);
            let body_stream = stream::unfold(file, |mut file| async move {
                let mut buf = vec![0u8; ATTACHMENT_STREAM_CHUNK_BYTES];
                match file.read(&mut buf).await {
                    Ok(0) => None,
                    Ok(n) => {
                        buf.truncate(n);
                        Some((Ok::<Bytes, std::io::Error>(Bytes::from(buf)), file))
                    }
                    Err(err) => Some((Err(err), file)),
                }
            });
            (StatusCode::OK, resp_headers, Body::from_stream(body_stream)).into_response()
        }
        None => error_status(StatusCode::NOT_FOUND, "Attachment not found"),
    }
}

#[derive(Debug, Default, Deserialize)]
pub(in crate::server) struct TabImageQuery {
    #[serde(default)]
    pub(in crate::server) path: String,
}

pub(in crate::server) async fn get_tab_image(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    Query(query): Query<TabImageQuery>,
) -> Response {
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    let if_none_match = headers
        .get(axum::http::header::IF_NONE_MATCH)
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);
    match read_inline_image_async(tab.cwd, query.path, if_none_match).await {
        Ok(InlineImageOutcome::NotModified { mime_type, etag }) => {
            let resp_headers = inline_image_headers(&mime_type, &etag);
            (StatusCode::NOT_MODIFIED, resp_headers).into_response()
        }
        Ok(InlineImageOutcome::Image {
            bytes,
            mime_type,
            etag,
        }) => {
            let resp_headers = inline_image_headers(&mime_type, &etag);
            (StatusCode::OK, resp_headers, bytes).into_response()
        }
        Err(InlineImageError::InvalidPath) => error_status(StatusCode::BAD_REQUEST, "Invalid path"),
        Err(InlineImageError::NotFound) => error_status(StatusCode::NOT_FOUND, "Image not found"),
        Err(InlineImageError::PermissionDenied) => {
            error_status(StatusCode::FORBIDDEN, "Permission denied")
        }
        Err(InlineImageError::TooLarge) => error_status(
            StatusCode::PAYLOAD_TOO_LARGE,
            format!(
                "Images can be at most {} MB",
                MAX_INLINE_IMAGE_BYTES / (1024 * 1024)
            ),
        ),
        Err(InlineImageError::UnsupportedMediaType) => error_status(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "File is not a supported image",
        ),
        Err(InlineImageError::Io(reason)) => {
            log_warn(&format!("Failed to read an inline image: {reason}"));
            error_status(
                StatusCode::INTERNAL_SERVER_ERROR,
                "The VM could not read the image",
            )
        }
    }
}

fn inline_image_headers(mime_type: &str, etag: &str) -> HeaderMap {
    let mut resp_headers = HeaderMap::new();
    if let Ok(ct) = axum::http::HeaderValue::from_str(mime_type) {
        resp_headers.insert(axum::http::header::CONTENT_TYPE, ct);
    }
    if let Ok(tag) = axum::http::HeaderValue::from_str(etag) {
        resp_headers.insert(axum::http::header::ETAG, tag);
    }
    resp_headers.insert(
        axum::http::header::CACHE_CONTROL,
        axum::http::HeaderValue::from_static("private, no-cache"),
    );
    resp_headers.insert(
        axum::http::header::X_CONTENT_TYPE_OPTIONS,
        axum::http::HeaderValue::from_static("nosniff"),
    );
    resp_headers
}
