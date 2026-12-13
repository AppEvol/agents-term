//! `<attached_notes>` prompt context formatter for agent tabs with attached persistent notes.
//!
//! When a user opens or attaches persistent notes to an agent tab, the daemon prepends a bounded
//! `<attached_notes>` XML-style block to the agent CLI prompt (matching `<reply_to>` in
//! `content/replies.rs`) while keeping the visible chat transcript clean.

use std::fmt::Write as _;

use crate::protocol::{NoteMediaItem, NoteMediaKind, ReminderNote};

/// Maximum total character budget for the entire `<attached_notes>...</attached_notes>` block.
pub const MAX_ATTACHED_NOTES_PROMPT_CHARS: usize = 8_000;
const MAX_NOTE_BODY_EXCERPT_CHARS: usize = 2_000;
const MIN_NOTE_BODY_EXCERPT_CHARS: usize = 120;
const MAX_INLINE_FIELD_CHARS: usize = 240;

const BLOCK_OPEN: &str = "<attached_notes>\n\
The following persistent notes are attached to and write-locked by this tab. \
To edit one, run `agentsterm-daemon reminder update <id>`.\n";
const BLOCK_CLOSE: &str = "</attached_notes>";

fn escape_xml_attr(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '"' => out.push_str("&quot;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            other => out.push(other),
        }
    }
    out
}

fn truncate_chars_with_ellipsis(text: &str, max_chars: usize) -> String {
    if max_chars == 0 {
        return String::new();
    }
    let mut chars = text.chars();
    let mut out = String::new();
    for _ in 0..max_chars {
        match chars.next() {
            Some(ch) => out.push(ch),
            None => return out,
        }
    }
    if chars.next().is_some() {
        out.pop();
        let mut res = out.trim_end().to_string();
        res.push('…');
        res
    } else {
        out
    }
}

fn format_media_summary(media: &[NoteMediaItem]) -> String {
    media
        .iter()
        .map(|item| {
            let label = match item.kind {
                NoteMediaKind::HtmlArtifact => item
                    .title
                    .as_deref()
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or(&item.name),
                NoteMediaKind::Image => &item.name,
            };
            format!("{} ({}, {})", item.id, item.kind.as_str(), label)
        })
        .collect::<Vec<_>>()
        .join(", ")
}

fn format_single_note(note: &ReminderNote, body_budget: usize) -> String {
    let mut out = String::new();
    let _ = writeln!(
        out,
        "<note id=\"{}\" title=\"{}\" status=\"{}\">",
        escape_xml_attr(&note.id),
        escape_xml_attr(&truncate_chars_with_ellipsis(
            note.title.trim(),
            MAX_INLINE_FIELD_CHARS
        )),
        note.status.as_str(),
    );

    if let Some(summary) = note
        .schedule_summary
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let _ = writeln!(
            out,
            "Schedule: {}",
            truncate_chars_with_ellipsis(summary, MAX_INLINE_FIELD_CHARS)
        );
    }

    if let Some(loc) = note
        .location
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let _ = writeln!(
            out,
            "Location: {}",
            truncate_chars_with_ellipsis(loc, MAX_INLINE_FIELD_CHARS)
        );
    }

    if !note.tags.is_empty() {
        let tags = truncate_chars_with_ellipsis(&note.tags.join(", "), MAX_INLINE_FIELD_CHARS);
        let _ = writeln!(out, "Tags: {tags}");
    }

    if !note.media.is_empty() {
        let media = truncate_chars_with_ellipsis(
            &format_media_summary(&note.media),
            MAX_INLINE_FIELD_CHARS * 2,
        );
        let _ = writeln!(out, "Media: {media}");
    }

    let trimmed_body = note.body.trim();
    if !trimmed_body.is_empty() && body_budget > 0 {
        let excerpt = truncate_chars_with_ellipsis(trimmed_body, body_budget);
        let _ = writeln!(out, "Body:\n{excerpt}");
    }

    out.push_str("</note>\n");
    out
}

/// Prepends a bounded `<attached_notes>` XML-style block to `prompt` when one or more notes are
/// attached to the tab. Returns `prompt` unchanged when `notes` is empty.
pub fn prompt_with_attached_notes(prompt: &str, notes: &[ReminderNote]) -> String {
    if notes.is_empty() {
        return prompt.to_string();
    }

    let wrapper_chars = BLOCK_OPEN.chars().count() + BLOCK_CLOSE.chars().count();
    let reserve_omission_chars = 120usize;
    let usable =
        MAX_ATTACHED_NOTES_PROMPT_CHARS.saturating_sub(wrapper_chars + reserve_omission_chars);
    let per_note_header_estimate = 220usize;
    let body_budget = usable
        .saturating_sub(notes.len().saturating_mul(per_note_header_estimate))
        .checked_div(notes.len())
        .unwrap_or(0)
        .clamp(MIN_NOTE_BODY_EXCERPT_CHARS, MAX_NOTE_BODY_EXCERPT_CHARS);

    let mut block = String::from(BLOCK_OPEN);
    let mut used_chars = BLOCK_OPEN.chars().count();
    let max_before_close =
        MAX_ATTACHED_NOTES_PROMPT_CHARS.saturating_sub(BLOCK_CLOSE.chars().count());

    for (idx, note) in notes.iter().enumerate() {
        let remaining_notes = notes.len() - idx;
        let omission_line = if remaining_notes > 1 {
            format!(
                "<!-- {remaining_notes} attached notes omitted; run `agentsterm-daemon reminder get <id>` -->\n"
            )
        } else {
            "<!-- 1 attached note omitted; run `agentsterm-daemon reminder get <id>` -->\n"
                .to_string()
        };
        let omission_chars = omission_line.chars().count();
        let entry = format_single_note(note, body_budget);
        let entry_chars = entry.chars().count();

        if used_chars + entry_chars <= max_before_close {
            block.push_str(&entry);
            used_chars += entry_chars;
            continue;
        }

        // Try fitting the note with a smaller body excerpt (or header-only) before omitting.
        let header_only = format_single_note(note, 0);
        let header_chars = header_only.chars().count();
        let available_for_this = max_before_close.saturating_sub(used_chars + omission_chars);
        if header_chars <= available_for_this {
            let shrunk_body = available_for_this.saturating_sub(header_chars + 8);
            let shrunk = format_single_note(note, shrunk_body);
            let shrunk_chars = shrunk.chars().count();
            if used_chars + shrunk_chars <= max_before_close {
                block.push_str(&shrunk);
                used_chars += shrunk_chars;
                continue;
            }
        }

        if used_chars + omission_chars <= max_before_close {
            block.push_str(&omission_line);
        }
        break;
    }

    block.push_str(BLOCK_CLOSE);

    if prompt.is_empty() {
        block
    } else {
        format!("{block}\n\n{prompt}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{AlertConfig, NoteStatus};
    use std::collections::BTreeMap;

    fn sample_note(id: &str, title: &str, body: &str) -> ReminderNote {
        ReminderNote {
            id: id.to_string(),
            title: title.to_string(),
            body: body.to_string(),
            status: NoteStatus::Active,
            pinned: false,
            tags: vec!["kids".to_string(), "summer".to_string()],
            location: Some("YMCA Pool".to_string()),
            duration_minutes: Some(30),
            metadata: BTreeMap::new(),
            media: vec![
                NoteMediaItem {
                    id: "med_aa11".to_string(),
                    kind: NoteMediaKind::Image,
                    name: "flyer.png".to_string(),
                    title: None,
                    mime_type: "image/png".to_string(),
                    bytes: 4200,
                    sha256: "abc".to_string(),
                    created_at: 1000,
                },
                NoteMediaItem {
                    id: "med_bb22".to_string(),
                    kind: NoteMediaKind::HtmlArtifact,
                    name: "camp-schedule.html".to_string(),
                    title: Some("Camp Schedule".to_string()),
                    mime_type: "text/html".to_string(),
                    bytes: 9100,
                    sha256: "def".to_string(),
                    created_at: 1001,
                },
            ],
            schedule: None,
            alert: AlertConfig::default(),
            snoozed_until_ms: None,
            last_triggered_at_ms: None,
            last_dismissed_at_ms: None,
            occurrence_count: 0,
            next_trigger_at_ms: None,
            schedule_summary: Some("Alarm · Tue, Thu 3:00 PM; Fri 5:00 PM".to_string()),
            locked_by_tab_id: Some("tab_1".to_string()),
            source_tab_id: None,
            source_message_id: None,
            created_at: 1000,
            updated_at: 1000,
        }
    }

    #[test]
    fn empty_notes_leaves_prompt_unchanged() {
        assert_eq!(prompt_with_attached_notes("Hello", &[]), "Hello");
    }

    #[test]
    fn prepends_escaped_attached_notes_block_with_metadata_and_cli_hint() {
        let note = sample_note(
            "note_0123abcd",
            "Camp \"Pickup\" & <Dropoff>",
            "Bring towel and sunscreen.",
        );
        let result = prompt_with_attached_notes("Reschedule Friday to 5:30 PM", &[note]);
        assert!(result.starts_with("<attached_notes>\n"));
        assert!(result.contains("agentsterm-daemon reminder update <id>"));
        assert!(result.contains(
            "<note id=\"note_0123abcd\" title=\"Camp &quot;Pickup&quot; &amp; &lt;Dropoff&gt;\" status=\"active\">"
        ));
        assert!(result.contains("Schedule: Alarm · Tue, Thu 3:00 PM; Fri 5:00 PM"));
        assert!(result.contains("Location: YMCA Pool"));
        assert!(result.contains("Tags: kids, summer"));
        assert!(result.contains(
            "Media: med_aa11 (image, flyer.png), med_bb22 (html_artifact, Camp Schedule)"
        ));
        assert!(result.contains("Body:\nBring towel and sunscreen."));
        assert!(result.ends_with("</attached_notes>\n\nReschedule Friday to 5:30 PM"));
    }

    #[test]
    fn caps_total_block_size_under_8000_chars_for_large_or_many_notes() {
        let big_body = "x".repeat(5_000);
        let notes: Vec<ReminderNote> = (0..12)
            .map(|i| sample_note(&format!("note_{i:04x}"), &format!("Note {i}"), &big_body))
            .collect();
        let result = prompt_with_attached_notes("Summarize these", &notes);
        let (block, rest) = result.split_once("\n\nSummarize these").unwrap();
        assert!(rest.is_empty());
        assert!(block.starts_with("<attached_notes>\n"));
        assert!(block.ends_with("</attached_notes>"));
        assert!(
            block.chars().count() <= MAX_ATTACHED_NOTES_PROMPT_CHARS,
            "block exceeded cap: {} chars",
            block.chars().count()
        );
    }
}
