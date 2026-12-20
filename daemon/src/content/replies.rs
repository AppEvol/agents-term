//! Message reply references, pinned message summaries, and prompt context injection.
//!
//! When the user replies to an earlier message in a non-shell tab, the daemon validates the target
//! message ID against the tab's persisted history, attaches a compact [`MessageReplyRef`] to the
//! user message (and any queued item), and wraps the agent CLI prompt with a bounded `<reply_to>`
//! excerpt while keeping the visible chat transcript clean.

use crate::content::attachments::attachments_label;
use crate::protocol::{
    ChatMessage, MessageReplyRef, MessageRole, MessageSegmentType, PinnedMessageSummary,
};
use crate::sys::util::{escape_xml_attr, summarize_task_prompt, truncate_chars_with_ellipsis};

/// Maximum characters stored in a compact preview (`MessageReplyRef.preview` /
/// `PinnedMessageSummary.preview`).
pub const MAX_REPLY_PREVIEW_CHARS: usize = 240;

/// Maximum characters included from a quoted message inside the `<reply_to>` prompt block.
pub const MAX_REPLY_PROMPT_CHARS: usize = 2_000;

/// Maximum byte length accepted for `replyToMessageId`.
pub const MAX_REPLY_MESSAGE_ID_LEN: usize = 128;

/// Normalizes and validates an optional `replyToMessageId` from a client request.
///
/// Blank or missing values normalize to `Ok(None)`. Non-empty values must be at most
/// [`MAX_REPLY_MESSAGE_ID_LEN`] printable ASCII characters without control chars or whitespace.
pub fn normalize_reply_to_message_id(raw: Option<&str>) -> Result<Option<String>, &'static str> {
    let Some(trimmed) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    if trimmed.len() > MAX_REPLY_MESSAGE_ID_LEN {
        return Err("replyToMessageId exceeds 128 characters");
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b':'))
    {
        return Err("replyToMessageId contains invalid characters");
    }
    Ok(Some(trimmed.to_string()))
}

/// Builds a compact single-line preview for a tab's latest assistant response.
///
/// Multi-segment turns (e.g. a swarm coordinator that posts "Dispatched worker...", calls tools,
/// and later concludes "PR merged and complete") store all text segments concatenated in `msg.text`.
/// Preferring the last non-empty text segment and stripping Markdown link targets before truncation
/// ensures the tab drawer and task summary card show the final outcome rather than the opening
/// status update or a half-truncated URL.
pub fn latest_assistant_preview(msg: &ChatMessage, max_chars: usize) -> Option<String> {
    let raw = msg
        .segments
        .iter()
        .rev()
        .filter(|s| s.seg_type == MessageSegmentType::Text)
        .filter_map(|s| s.text.as_deref().map(str::trim))
        .find(|s| !s.is_empty())
        .or_else(|| {
            let t = msg.text.trim();
            (!t.is_empty()).then_some(t)
        })?;
    summarize_task_prompt(raw, max_chars).or_else(|| {
        let collapsed = raw.split_whitespace().collect::<Vec<_>>().join(" ");
        (!collapsed.is_empty()).then(|| truncate_chars_with_ellipsis(&collapsed, max_chars))
    })
}

/// Builds a compact single-line preview for a chat message (for reply cards and pinned banners).
pub fn message_preview_text(msg: &ChatMessage, max_chars: usize) -> String {
    let raw = if !msg.text.trim().is_empty() {
        msg.text.as_str()
    } else if !msg.attachments.is_empty() {
        return truncate_chars_with_ellipsis(&attachments_label(&msg.attachments), max_chars);
    } else if let Some(art) = msg.artifacts.first() {
        let title = art.title.trim();
        let label = if title.is_empty() {
            "HTML artifact".to_string()
        } else {
            format!("Artifact: {title}")
        };
        return truncate_chars_with_ellipsis(&label, max_chars);
    } else if let Some(err) = msg
        .error
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        err
    } else if !msg.tool_calls.is_empty() {
        let count = msg.tool_calls.len();
        let label = if count == 1 {
            format!("Tool: {}", msg.tool_calls[0].name)
        } else {
            format!("{count} tool calls")
        };
        return truncate_chars_with_ellipsis(&label, max_chars);
    } else {
        return "Message".to_string();
    };

    let collapsed = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    truncate_chars_with_ellipsis(&collapsed, max_chars)
}

/// Builds a compact [`MessageReplyRef`] snapshot for `msg`.
pub fn message_reply_ref(msg: &ChatMessage) -> MessageReplyRef {
    MessageReplyRef {
        message_id: msg.id.clone(),
        role: msg.role,
        preview: message_preview_text(msg, MAX_REPLY_PREVIEW_CHARS),
    }
}

/// Builds a compact [`PinnedMessageSummary`] for `msg`.
pub fn message_pinned_summary(msg: &ChatMessage) -> PinnedMessageSummary {
    PinnedMessageSummary {
        id: msg.id.clone(),
        role: msg.role,
        preview: message_preview_text(msg, MAX_REPLY_PREVIEW_CHARS),
        created_at: msg.created_at,
        pinned_at: msg.pinned_at.unwrap_or(msg.updated_at),
    }
}

/// Sanitizes a persisted [`MessageReplyRef`] loaded from disk, discarding malformed entries.
pub fn normalize_persisted_reply_ref(reply: Option<MessageReplyRef>) -> Option<MessageReplyRef> {
    let mut r = reply?;
    let id = normalize_reply_to_message_id(Some(&r.message_id)).ok()??;
    r.message_id = id;
    let collapsed = r.preview.split_whitespace().collect::<Vec<_>>().join(" ");
    r.preview = truncate_chars_with_ellipsis(&collapsed, MAX_REPLY_PREVIEW_CHARS);
    Some(r)
}

/// Extracts a richer multi-line bounded excerpt from a quoted message for the agent CLI prompt.
pub fn message_reply_excerpt(msg: &ChatMessage) -> String {
    let raw = msg.text.trim();
    if raw.is_empty() {
        message_preview_text(msg, MAX_REPLY_PROMPT_CHARS)
    } else {
        truncate_chars_with_ellipsis(raw, MAX_REPLY_PROMPT_CHARS)
    }
}

fn role_label(role: MessageRole) -> &'static str {
    match role {
        MessageRole::User => "user",
        MessageRole::Assistant => "assistant",
    }
}

/// Maximum total characters included in a `<prior_conversation>` context block when restarting
/// from an edited mid-conversation user message.
pub const MAX_PRIOR_CONVERSATION_CHARS: usize = 24_000;

/// Maximum characters included for any single message inside `<prior_conversation>`.
const MAX_PRIOR_MESSAGE_CHARS: usize = 3_000;

fn format_prior_conversation_entry(msg: &ChatMessage) -> Option<String> {
    let speaker = match msg.role {
        MessageRole::User => "User",
        MessageRole::Assistant => "Assistant",
    };
    let mut parts: Vec<String> = Vec::new();
    let body = msg.text.trim();
    if !body.is_empty() {
        parts.push(truncate_chars_with_ellipsis(body, MAX_PRIOR_MESSAGE_CHARS));
    }
    if !msg.attachments.is_empty() {
        let names: Vec<&str> = msg
            .attachments
            .iter()
            .map(|a| a.name.trim())
            .filter(|n| !n.is_empty())
            .collect();
        if names.is_empty() {
            parts.push(attachments_label(&msg.attachments));
        } else {
            parts.push(format!("[Attachments: {}]", names.join(", ")));
        }
    }
    if !msg.tool_calls.is_empty() {
        let mut tools: Vec<String> = Vec::new();
        for tc in msg.tool_calls.iter().take(12) {
            let summary = tc.input_summary.trim();
            if summary.is_empty() {
                tools.push(tc.name.clone());
            } else {
                tools.push(format!(
                    "{}({})",
                    tc.name,
                    truncate_chars_with_ellipsis(summary, 80)
                ));
            }
        }
        if msg.tool_calls.len() > 12 {
            tools.push(format!("+{} more", msg.tool_calls.len() - 12));
        }
        parts.push(format!("[Tools used: {}]", tools.join(", ")));
    }
    if !msg.artifacts.is_empty() {
        let titles: Vec<&str> = msg
            .artifacts
            .iter()
            .map(|a| {
                let t = a.title.trim();
                if t.is_empty() {
                    "HTML artifact"
                } else {
                    t
                }
            })
            .collect();
        parts.push(format!("[Artifacts: {}]", titles.join(", ")));
    }
    if let Some(err) = msg
        .error
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        parts.push(format!(
            "[Error: {}]",
            truncate_chars_with_ellipsis(err, 240)
        ));
    }
    if parts.is_empty() {
        None
    } else {
        Some(format!("{speaker}: {}", parts.join("\n")))
    }
}

/// Prepends a bounded `<prior_conversation>` context block when restarting an agent session
/// after editing a mid-conversation user message. Returns `prompt` unchanged when there are no
/// prior retained messages (e.g. editing the first user message).
pub fn prompt_with_prior_conversation(prompt: &str, prior_messages: &[ChatMessage]) -> String {
    if prior_messages.is_empty() {
        return prompt.to_string();
    }

    let formatted: Vec<String> = prior_messages
        .iter()
        .filter_map(format_prior_conversation_entry)
        .collect();
    if formatted.is_empty() {
        return prompt.to_string();
    }

    let mut kept_rev: Vec<String> = Vec::new();
    let mut used_chars = 0usize;
    let mut omitted_count = 0usize;
    for entry in formatted.into_iter().rev() {
        let entry_chars = entry.chars().count();
        let sep_chars = if kept_rev.is_empty() { 0 } else { 2 };
        if used_chars + sep_chars + entry_chars <= MAX_PRIOR_CONVERSATION_CHARS {
            used_chars += sep_chars + entry_chars;
            kept_rev.push(entry);
        } else if kept_rev.is_empty() {
            kept_rev.push(truncate_chars_with_ellipsis(
                &entry,
                MAX_PRIOR_CONVERSATION_CHARS,
            ));
            used_chars = MAX_PRIOR_CONVERSATION_CHARS;
        } else {
            omitted_count += 1;
        }
    }
    kept_rev.reverse();

    let mut block = String::from(
        "<prior_conversation>\nThe user edited an earlier message and restarted the conversation from this point. Here is the prior conversation up to that point for context:\n\n",
    );
    if omitted_count > 0 {
        block.push_str(&format!(
            "[... {omitted_count} earlier message(s) omitted for brevity ...]\n\n"
        ));
    }
    block.push_str(&kept_rev.join("\n\n"));
    block.push_str("\n</prior_conversation>");

    if prompt.is_empty() {
        block
    } else {
        format!("{block}\n\n{prompt}")
    }
}

/// Prepends a `<reply_to>` context block to the agent CLI prompt when the user is replying to an
/// earlier message. The visible chat transcript keeps only the original user text.
pub fn prompt_with_reply(prompt: &str, reply: Option<(&MessageReplyRef, &str)>) -> String {
    let Some((reply_ref, excerpt)) = reply else {
        return prompt.to_string();
    };
    let body = excerpt.trim();
    let effective_body = if body.is_empty() {
        reply_ref.preview.trim()
    } else {
        body
    };
    let block = format!(
        "<reply_to role=\"{}\" message_id=\"{}\">\n{}\n</reply_to>",
        role_label(reply_ref.role),
        escape_xml_attr(&reply_ref.message_id),
        effective_body,
    );
    if prompt.is_empty() {
        block
    } else {
        format!("{block}\n\n{prompt}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{HtmlArtifact, MessageAttachment, MessageStatus, ToolCallItem};

    fn base_msg(id: &str, role: MessageRole, text: &str) -> ChatMessage {
        ChatMessage {
            id: id.to_string(),
            tab_id: "tab_1".to_string(),
            role,
            text: text.to_string(),
            thinking: None,
            tool_calls: Vec::new(),
            segments: Vec::new(),
            denied_actions: Vec::new(),
            permission_mode: None,
            status: MessageStatus::Complete,
            error: None,
            usage: None,
            created_at: 1000,
            updated_at: 1000,
            attachments: Vec::new(),
            skills: Vec::new(),
            artifacts: Vec::new(),
            exit_code: None,
            model: None,
            sign_in_command: None,
            client_mutation_id: None,
            merged_client_mutation_ids: Vec::new(),
            pinned: false,
            pinned_at: None,
            reply_to: None,
        }
    }

    #[test]
    fn normalize_reply_id_validates_bounds_and_charset() {
        assert_eq!(normalize_reply_to_message_id(None), Ok(None));
        assert_eq!(normalize_reply_to_message_id(Some("   ")), Ok(None));
        assert_eq!(
            normalize_reply_to_message_id(Some("  msg_abc-123:4.5  ")),
            Ok(Some("msg_abc-123:4.5".to_string()))
        );
        assert!(normalize_reply_to_message_id(Some(&"a".repeat(129))).is_err());
        assert!(normalize_reply_to_message_id(Some("msg bad space")).is_err());
        assert!(normalize_reply_to_message_id(Some("msg\"quote")).is_err());
        assert!(normalize_reply_to_message_id(Some("msg\nnewline")).is_err());
    }

    #[test]
    fn message_preview_handles_text_attachments_artifacts_errors_and_tools() {
        let m_text = base_msg(
            "m1",
            MessageRole::Assistant,
            "  Hello\n\n  world   from\tagent  ",
        );
        assert_eq!(message_preview_text(&m_text, 240), "Hello world from agent");

        let long_text = "x".repeat(300);
        let m_long = base_msg("m2", MessageRole::User, &long_text);
        let preview = message_preview_text(&m_long, 20);
        assert_eq!(preview.chars().count(), 20);
        assert!(preview.ends_with('…'));

        let mut m_att = base_msg("m3", MessageRole::User, "");
        m_att.attachments.push(MessageAttachment {
            id: "att_1".to_string(),
            name: "a.png".to_string(),
            mime_type: "image/png".to_string(),
            bytes: 100,
            path: None,
        });
        assert_eq!(message_preview_text(&m_att, 240), "[1 image]");

        let mut m_art = base_msg("m4", MessageRole::Assistant, "");
        m_art.artifacts.push(HtmlArtifact {
            id: "art_1".to_string(),
            tab_id: "tab_1".to_string(),
            message_id: Some("m4".to_string()),
            title: "Build Report".to_string(),
            mime_type: "text/html".to_string(),
            bytes: 512,
            sha256: Some("abc".to_string()),
            created_at: 1000,
            updated_at: Some(1000),
            gist_id: None,
            gist_url: None,
        });
        assert_eq!(message_preview_text(&m_art, 240), "Artifact: Build Report");

        let mut m_err = base_msg("m5", MessageRole::Assistant, "");
        m_err.error = Some("Timed out".to_string());
        assert_eq!(message_preview_text(&m_err, 240), "Timed out");

        let mut m_tool = base_msg("m6", MessageRole::Assistant, "");
        m_tool.tool_calls.push(ToolCallItem {
            id: "t1".to_string(),
            name: "Bash".to_string(),
            input_summary: "ls".to_string(),
            input_json: None,
            output: None,
            status: crate::protocol::ToolCallStatus::Done,
            duration_ms: None,
            has_details: false,
        });
        assert_eq!(message_preview_text(&m_tool, 240), "Tool: Bash");

        let m_empty = base_msg("m7", MessageRole::Assistant, "");
        assert_eq!(message_preview_text(&m_empty, 240), "Message");
    }

    #[test]
    fn latest_assistant_preview_prefers_final_text_segment_and_cleans_markdown_links() {
        let mut msg = base_msg(
            "m_multi",
            MessageRole::Assistant,
            "Dispatched pr-shepherd to open the PR.\n\n**[PR #526](https://github.com/AppEvol/agents-term/pull/526)** passed CI and is now merged into `main`!",
        );
        msg.segments = vec![
            crate::protocol::MessageSegment::tool("t1"),
            crate::protocol::MessageSegment::text(
                "Dispatched `pr-shepherd` to push and open the PR.",
            ),
            crate::protocol::MessageSegment::tool("t2"),
            crate::protocol::MessageSegment::text(
                "**[PR #526](https://github.com/AppEvol/agents-term/pull/526)** passed CI and is now merged into `main`!",
            ),
        ];
        assert_eq!(
            latest_assistant_preview(&msg, 120).as_deref(),
            Some("**PR #526** passed CI and is now merged into main!")
        );

        let plain = base_msg("m_plain", MessageRole::Assistant, "All fixed!");
        assert_eq!(
            latest_assistant_preview(&plain, 120).as_deref(),
            Some("All fixed!")
        );
    }

    #[test]
    fn prompt_with_reply_prepends_escaped_block() {
        let r = MessageReplyRef {
            message_id: "msg_a1".to_string(),
            role: MessageRole::Assistant,
            preview: "Short preview".to_string(),
        };
        let combined = prompt_with_reply("Please explain step 2", Some((&r, "Line 1\nLine 2")));
        assert_eq!(
            combined,
            "<reply_to role=\"assistant\" message_id=\"msg_a1\">\nLine 1\nLine 2\n</reply_to>\n\nPlease explain step 2"
        );
        assert_eq!(prompt_with_reply("Plain prompt", None), "Plain prompt");
    }

    #[test]
    fn prompt_with_prior_conversation_is_noop_when_empty_and_formats_retained_turns() {
        assert_eq!(prompt_with_prior_conversation("Hello", &[]), "Hello");

        let u1 = base_msg("m1", MessageRole::User, "What is 1+1?");
        let mut a1 = base_msg("m2", MessageRole::Assistant, "2");
        a1.tool_calls.push(ToolCallItem {
            id: "t1".to_string(),
            name: "Bash".to_string(),
            input_summary: "echo 2".to_string(),
            input_json: None,
            output: None,
            status: crate::protocol::ToolCallStatus::Done,
            duration_ms: None,
            has_details: false,
        });
        let combined = prompt_with_prior_conversation("Now compute 2+2", &[u1, a1]);
        assert!(combined.starts_with("<prior_conversation>\n"));
        assert!(combined.contains("User: What is 1+1?"));
        assert!(combined.contains("Assistant: 2\n[Tools used: Bash(echo 2)]"));
        assert!(combined.ends_with("</prior_conversation>\n\nNow compute 2+2"));
    }

    #[test]
    fn prompt_with_prior_conversation_bounds_total_length_and_keeps_recent_turns() {
        let msgs: Vec<ChatMessage> = (0..20)
            .map(|i| {
                base_msg(
                    &format!("m{i}"),
                    MessageRole::User,
                    &format!("msg-{i} {}", "x".repeat(2500)),
                )
            })
            .collect();
        let combined = prompt_with_prior_conversation("Edited prompt", &msgs);
        assert!(combined.contains("earlier message(s) omitted"));
        assert!(combined.contains("msg-19"));
        assert!(combined.ends_with("</prior_conversation>\n\nEdited prompt"));
    }
}
