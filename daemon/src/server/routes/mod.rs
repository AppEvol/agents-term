mod artifacts;
mod messages;
mod system;
mod tabs;

use axum::http::StatusCode;
use axum::response::Response;

use crate::content::attachments::resolve_attachments_async;
use crate::content::skills::validate_skills;
use crate::protocol::{MessageAttachment, MessageSkillInput, TabRecord};
use crate::store::{
    CreateTabError, EnqueueMessageError, MAX_OPEN_TABS, MAX_QUEUED_MESSAGES_PER_TAB,
};

use super::auth::error_status;

pub(super) use artifacts::{
    get_tab_artifact, get_tab_artifact_content, get_tab_artifacts, post_tab_artifact,
    post_tab_artifact_publish_gist, put_tab_artifact,
};
pub(super) use messages::{
    get_tab_attachment, get_tab_message_tool_call, get_tab_messages, post_tab_attachment,
    post_tab_messages,
};
pub(super) use system::{
    delete_daemon_update, delete_debug_trace, get_app_status, get_daemon_update, get_dumps, get_fs,
    get_info, get_models, get_usage, not_found, post_app_command, post_daemon_rollback,
    post_daemon_update, post_debug_trace, post_dumps,
};
pub(super) use tabs::{
    delete_tab, delete_tab_queue_item, get_closed_tabs, get_tabs, patch_tab,
    post_revive_closed_tab, post_tab_interrupt, post_tab_read, post_tab_sign_in, post_tab_stdin,
    post_tabs,
};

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

fn create_tab_error_response(err: CreateTabError) -> Response {
    match err {
        CreateTabError::InvalidCwd(err) => error_status(StatusCode::BAD_REQUEST, err),
        CreateTabError::OpenTabLimitReached => error_status(
            StatusCode::CONFLICT,
            format!("The limit is {MAX_OPEN_TABS} open tabs. Close a tab to make room."),
        ),
    }
}

fn enqueue_error_response(err: EnqueueMessageError) -> Response {
    match err {
        EnqueueMessageError::QueueFull => error_status(
            StatusCode::CONFLICT,
            format!(
                "This tab already has {MAX_QUEUED_MESSAGES_PER_TAB} queued messages. Wait for them to send or remove one."
            ),
        ),
        EnqueueMessageError::NotFound => error_status(StatusCode::NOT_FOUND, "Tab not found"),
    }
}
