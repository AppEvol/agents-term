//! REST handlers for a tab's HTML artifacts. Storage is in `content/artifacts.rs`.

use axum::extract::{Path as AxumPath, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use std::sync::Arc;

use crate::content::artifacts::{
    artifact_filename, create_artifact_async, get_artifact_async, publish_artifact_to_gist_async,
    read_artifact_content_async, update_artifact_async, ArtifactError, PublishGistError,
    MAX_ARTIFACTS_PER_TAB, MAX_ARTIFACT_BYTES,
};
use crate::protocol::{
    ArtifactsResponse, CreateArtifactRequest, ErrorResponse, PublishArtifactGistRequest,
    PublishArtifactGistResponse, SingleArtifactResponse, UpdateArtifactRequest, WsServerEvent,
};
use crate::sys::log::log_warn;

use super::super::auth::{error_status, json_status, parse_optional_json, parse_required_json};
use super::super::AppState;

pub(in crate::server) async fn get_tab_artifacts(
    State(st): State<Arc<AppState>>,
    AxumPath(tab_id): AxumPath<String>,
) -> Response {
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let artifacts = st.list_tab_artifacts(&tab_id).await;
    json_status(StatusCode::OK, ArtifactsResponse { artifacts })
}

pub(in crate::server) async fn post_tab_artifact(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    body: axum::body::Bytes,
) -> Response {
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
    let explicit_message_id = req.message_id.and_then(|s| {
        let trimmed = s.trim();
        (!trimmed.is_empty()).then(|| trimmed.to_string())
    });
    let resolved_message_id = explicit_message_id.or_else(|| st.runner.active_message_id(&tab_id));

    let created =
        create_artifact_async(tab_id.clone(), html, req.title, resolved_message_id.clone()).await;

    match created {
        Ok(artifact) => {
            st.artifacts_cache.invalidate(&tab_id);
            if let Some(ref mid) = resolved_message_id {
                st.runner
                    .attach_artifact_to_message(&tab_id, mid, artifact.clone());
            }
            if let Some(tab_pub) = st.store.tab_publish_lock(&tab_id) {
                let _pub_guard = tab_pub.lock();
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

pub(in crate::server) async fn get_tab_artifact(
    State(st): State<Arc<AppState>>,
    AxumPath((tab_id, artifact_id)): AxumPath<(String, String)>,
) -> Response {
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    match get_artifact_async(tab_id, artifact_id).await {
        Some(artifact) => json_status(StatusCode::OK, SingleArtifactResponse { artifact }),
        None => error_status(StatusCode::NOT_FOUND, "Artifact not found"),
    }
}

pub(in crate::server) async fn put_tab_artifact(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, artifact_id)): AxumPath<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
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
    let explicit_message_id = req.message_id.and_then(|s| {
        let trimmed = s.trim();
        (!trimmed.is_empty()).then(|| trimmed.to_string())
    });
    // The reply being written now also shows the updated artifact, so the user sees the new
    // version next to the message that announces it instead of only on the original message.
    let reply_message_id = explicit_message_id.or_else(|| st.runner.active_message_id(&tab_id));

    let updated = update_artifact_async(tab_id.clone(), artifact_id, html, req.title).await;

    match updated {
        Ok(artifact) => {
            st.artifacts_cache.invalidate(&tab_id);
            st.runner.refresh_artifact_in_messages(&tab_id, &artifact);
            if let Some(ref mid) = reply_message_id {
                st.runner
                    .attach_artifact_to_message(&tab_id, mid, artifact.clone());
            }
            if let Some(tab_pub) = st.store.tab_publish_lock(&tab_id) {
                let _pub_guard = tab_pub.lock();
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

pub(in crate::server) async fn get_tab_artifact_content(
    State(st): State<Arc<AppState>>,
    AxumPath((tab_id, artifact_id)): AxumPath<(String, String)>,
) -> Response {
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let aid_for_slug = artifact_id.clone();
    match read_artifact_content_async(tab_id, artifact_id).await {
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

pub(in crate::server) async fn post_tab_artifact_publish_gist(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath((tab_id, artifact_id)): AxumPath<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
    if st.store.get_tab(&tab_id).is_none() {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    }
    let req: PublishArtifactGistRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    let force = req.force.unwrap_or(false);

    match publish_artifact_to_gist_async(tab_id.clone(), artifact_id, force).await {
        Ok((artifact, already_published)) => {
            if !already_published {
                st.artifacts_cache.invalidate(&tab_id);
                st.info_probe_cache.invalidate();
                if let Some(mid) = artifact.message_id.as_deref().filter(|s| !s.is_empty()) {
                    st.runner
                        .attach_artifact_to_message(&tab_id, mid, artifact.clone());
                }
                st.runner.refresh_artifact_in_messages(&tab_id, &artifact);
                if let Some(tab_pub) = st.store.tab_publish_lock(&tab_id) {
                    let _pub_guard = tab_pub.lock();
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
