//! Image attachments for chat messages.
//!
//! The app uploads each image to a private per-tab folder before sending the message that
//! references it. The agent is then handed the file path in its prompt and opens the file
//! itself, which works the same way for every agent CLI.

use std::collections::HashSet;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use crate::protocol::{ChatMessage, MessageAttachment, TabRecord};
use crate::sys::config::{ensure_dir_0700, tab_attachments_dir};
use crate::sys::util::rand_hex;

pub const MAX_ATTACHMENT_BYTES: usize = 8 * 1024 * 1024;
pub const MAX_ATTACHMENTS_PER_MESSAGE: usize = 8;
/// Maximum unreferenced (uploaded-but-unsent) image files allowed per tab at one time.
pub const MAX_UNSTAGED_ATTACHMENTS_PER_TAB: usize = 32;
/// Uploads that no message references are removed after this long.
const STALE_UPLOAD_AGE: Duration = Duration::from_secs(24 * 60 * 60);

/// Supported image types as `(file extension, MIME type)`.
const IMAGE_TYPES: [(&str, &str); 5] = [
    ("png", "image/png"),
    ("jpg", "image/jpeg"),
    ("gif", "image/gif"),
    ("webp", "image/webp"),
    ("bmp", "image/bmp"),
];

#[derive(Debug, PartialEq, Eq, thiserror::Error)]
pub enum StageError {
    #[error("Empty attachment body")]
    Empty,
    #[error("Attachment exceeds maximum allowed size")]
    TooLarge,
    #[error("Unsupported image format")]
    UnsupportedType,
    #[error("Too many unsent staged attachments for this tab")]
    TooManyStaged,
    #[error("{0}")]
    Io(String),
}

pub fn supported_mime_types() -> Vec<&'static str> {
    IMAGE_TYPES.iter().map(|(_, mime)| *mime).collect()
}

/// Identifies the image type from the file's leading bytes. The type the client claims is
/// never trusted.
pub fn sniff_image(bytes: &[u8]) -> Option<(&'static str, &'static str)> {
    let ext = if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        "png"
    } else if bytes.starts_with(b"\xff\xd8\xff") {
        "jpg"
    } else if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        "gif"
    } else if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        "webp"
    } else if bytes.starts_with(b"BM") && bytes.len() >= 26 {
        "bmp"
    } else {
        return None;
    };
    IMAGE_TYPES.iter().find(|(e, _)| *e == ext).copied()
}

pub fn is_safe_attachment_id(id: &str) -> bool {
    id.strip_prefix("att_")
        .map(|hex| !hex.is_empty() && hex.len() <= 64 && hex.bytes().all(|b| b.is_ascii_hexdigit()))
        .unwrap_or(false)
}

fn describe(id: &str, ext: &str, mime: &str, bytes: u64, path: &Path) -> MessageAttachment {
    MessageAttachment {
        id: id.to_string(),
        name: format!("{id}.{ext}"),
        mime_type: mime.to_string(),
        bytes,
        path: Some(path.to_string_lossy().into_owned()),
    }
}

/// Writes an uploaded image into the tab's attachment folder and returns its description.
/// The file name is chosen here, never by the client, and an existing file is never replaced.
pub(crate) fn stage_attachment(
    tab_id: &str,
    bytes: &[u8],
) -> Result<MessageAttachment, StageError> {
    if bytes.is_empty() {
        return Err(StageError::Empty);
    }
    if bytes.len() > MAX_ATTACHMENT_BYTES {
        return Err(StageError::TooLarge);
    }
    let (ext, mime) = sniff_image(bytes).ok_or(StageError::UnsupportedType)?;
    let dir = tab_attachments_dir(tab_id).ok_or_else(|| StageError::Io("Invalid tab".into()))?;
    ensure_dir_0700(&dir).map_err(|e| StageError::Io(e.to_string()))?;

    let id = format!("att_{}", rand_hex(8));
    let path = dir.join(format!("{id}.{ext}"));
    let written = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&path)
        .and_then(|mut file| file.write_all(bytes));
    if let Err(err) = written {
        let _ = fs::remove_file(&path);
        return Err(StageError::Io(err.to_string()));
    }
    Ok(describe(&id, ext, mime, bytes.len() as u64, &path))
}

pub(crate) fn find_attachment_in(dir: &Path, id: &str) -> Option<MessageAttachment> {
    if !is_safe_attachment_id(id) {
        return None;
    }
    let dir_meta = fs::symlink_metadata(dir).ok()?;
    if dir_meta.file_type().is_symlink() || !dir_meta.is_dir() {
        return None;
    }
    IMAGE_TYPES.iter().find_map(|(ext, mime)| {
        let path = dir.join(format!("{id}.{ext}"));
        let lmeta = fs::symlink_metadata(&path).ok()?;
        if lmeta.file_type().is_symlink() || !lmeta.is_file() {
            return None;
        }
        // Open with O_NOFOLLOW to defeat symlink swaps and verify the opened inode is a regular file.
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&path)
            .ok()?;
        let fmeta = file.metadata().ok()?;
        fmeta
            .is_file()
            .then(|| describe(id, ext, mime, fmeta.len(), &path))
    })
}

/// Sweeps stale uploads, enforces the unstaged quota, and stages a new attachment
/// on Tokio's blocking pool.
pub async fn stage_attachment_async(
    tab_id: String,
    bytes: impl AsRef<[u8]> + Send + 'static,
    referenced: HashSet<String>,
) -> Result<MessageAttachment, StageError> {
    tokio::task::spawn_blocking(move || {
        sweep_stale_uploads(&tab_id, &referenced);
        check_unstaged_quota(&tab_id, &referenced)?;
        stage_attachment(&tab_id, bytes.as_ref())
    })
    .await
    .unwrap_or_else(|e| Err(StageError::Io(e.to_string())))
}

/// Finds a staged attachment of a tab by id.
fn find_attachment(tab_id: &str, id: &str) -> Option<MessageAttachment> {
    let dir = tab_attachments_dir(tab_id)?;
    find_attachment_in(&dir, id)
}

/// Locates a staged attachment and reads its bytes on Tokio's blocking pool.
/// Returns `(mime_type, bytes)` when the attachment exists and is a regular file.
pub async fn read_attachment_async(
    tab_id: String,
    attachment_id: String,
) -> Option<(String, Vec<u8>)> {
    tokio::task::spawn_blocking(move || read_attachment(&tab_id, &attachment_id))
        .await
        .ok()
        .flatten()
}

fn read_attachment(tab_id: &str, attachment_id: &str) -> Option<(String, Vec<u8>)> {
    let found = find_attachment(tab_id, attachment_id)?;
    let path = found.path.as_deref()?;
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
        .ok()?;
    if !file.metadata().ok()?.is_file() {
        return None;
    }
    let mut bytes = Vec::new();
    file.read_to_end(&mut bytes).ok()?;
    Some((found.mime_type, bytes))
}

/// Resolves the attachment ids of a message into descriptions, in order and without
/// duplicates. Fails with a user-facing reason if an id is unknown or there are too many.
fn resolve_attachments(tab_id: &str, items: &[String]) -> Result<Vec<MessageAttachment>, String> {
    let mut seen = HashSet::new();
    let mut resolved = Vec::new();
    for item in items {
        let id = item.trim();
        if id.is_empty() || !seen.insert(id.to_string()) {
            continue;
        }
        let found = find_attachment(tab_id, id)
            .ok_or_else(|| format!("Attachment not found: {id}. Attach the image again."))?;
        resolved.push(found);
    }
    if resolved.len() > MAX_ATTACHMENTS_PER_MESSAGE {
        return Err(format!(
            "A message can have at most {MAX_ATTACHMENTS_PER_MESSAGE} images"
        ));
    }
    Ok(resolved)
}

/// Async version of `resolve_attachments` that skips blocking dispatch when `items` is empty
/// and otherwise runs filesystem checks on Tokio's blocking pool.
pub async fn resolve_attachments_async(
    tab_id: String,
    items: Vec<String>,
) -> Result<Vec<MessageAttachment>, String> {
    if items.is_empty() {
        return Ok(Vec::new());
    }
    tokio::task::spawn_blocking(move || resolve_attachments(&tab_id, &items))
        .await
        .map_err(|e| format!("Failed to resolve attachments: {e}"))?
}

/// Keeps only well-formed attachment descriptions from persisted state.
pub fn normalize_attachments(items: Vec<MessageAttachment>) -> Vec<MessageAttachment> {
    items
        .into_iter()
        .filter(|a| is_safe_attachment_id(&a.id))
        .collect()
}

/// Ids of every attachment a tab's history or queue still refers to.
pub fn referenced_attachment_ids(tab: &TabRecord, messages: &[ChatMessage]) -> HashSet<String> {
    let mut ids = HashSet::new();
    for msg in messages {
        for att in &msg.attachments {
            ids.insert(att.id.clone());
        }
    }
    for queued in &tab.queued_messages {
        for att in &queued.attachments {
            ids.insert(att.id.clone());
        }
    }
    ids
}

/// Deletes the files of attachments that will never be sent (e.g. a removed queued message).
fn remove_attachment_files(tab_id: &str, attachments: &[MessageAttachment]) {
    let Some(dir) = tab_attachments_dir(tab_id) else {
        return;
    };
    let ids: HashSet<&str> = attachments.iter().map(|a| a.id.as_str()).collect();
    for id in ids.into_iter().filter(|id| is_safe_attachment_id(id)) {
        for (ext, _) in IMAGE_TYPES {
            let _ = fs::remove_file(dir.join(format!("{id}.{ext}")));
        }
    }
}

/// Async version of `remove_attachment_files` that runs file deletions on Tokio's blocking pool.
pub async fn remove_attachment_files_async(tab_id: String, attachments: Vec<MessageAttachment>) {
    if attachments.is_empty() {
        return;
    }
    let _ =
        tokio::task::spawn_blocking(move || remove_attachment_files(&tab_id, &attachments)).await;
}

/// Removes uploads older than a day that no message or queued message refers to: images
/// the user attached and then never sent.
fn sweep_stale_uploads(tab_id: &str, referenced: &HashSet<String>) {
    if let Some(dir) = tab_attachments_dir(tab_id) {
        sweep_dir_older_than(&dir, referenced, STALE_UPLOAD_AGE);
    }
}

/// Counts uploaded files in a tab's attachment directory that no message or queued message
/// references yet.
fn count_unstaged_uploads(tab_id: &str, referenced: &HashSet<String>) -> usize {
    let Some(dir) = tab_attachments_dir(tab_id) else {
        return 0;
    };
    count_unstaged_in_dir(&dir, referenced)
}

fn count_unstaged_in_dir(dir: &Path, referenced: &HashSet<String>) -> usize {
    let Ok(entries) = fs::read_dir(dir) else {
        return 0;
    };
    entries
        .flatten()
        .filter(|entry| {
            let Ok(ft) = entry.file_type() else {
                return false;
            };
            if ft.is_symlink() || !ft.is_file() {
                return false;
            }
            let path = entry.path();
            let id = path.file_stem().and_then(|s| s.to_str()).unwrap_or("");
            !referenced.contains(id)
        })
        .count()
}

/// Checks that staging another upload will not exceed `MAX_UNSTAGED_ATTACHMENTS_PER_TAB`.
fn check_unstaged_quota(tab_id: &str, referenced: &HashSet<String>) -> Result<(), StageError> {
    if count_unstaged_uploads(tab_id, referenced) >= MAX_UNSTAGED_ATTACHMENTS_PER_TAB {
        return Err(StageError::TooManyStaged);
    }
    Ok(())
}

fn sweep_dir_older_than(dir: &Path, referenced: &HashSet<String>, max_age: Duration) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    let now = SystemTime::now();
    for entry in entries.flatten() {
        let path: PathBuf = entry.path();
        let id = path.file_stem().and_then(|s| s.to_str()).unwrap_or("");
        if referenced.contains(id) {
            continue;
        }
        let age = entry
            .metadata()
            .and_then(|m| m.modified())
            .ok()
            .and_then(|modified| now.duration_since(modified).ok());
        if age.map(|a| a >= max_age).unwrap_or(false) {
            let _ = fs::remove_file(&path);
        }
    }
}

/// The prompt handed to the agent CLI: the user's text followed by the image file paths.
pub fn prompt_with_attachments(text: &str, attachments: &[MessageAttachment]) -> String {
    let paths: Vec<&str> = attachments
        .iter()
        .filter_map(|a| a.path.as_deref())
        .collect();
    if paths.is_empty() {
        return text.to_string();
    }
    let noun = if paths.len() == 1 { "image" } else { "images" };
    let mut out = String::new();
    let text = text.trim();
    if text.is_empty() {
        out.push_str(&format!("Look at the attached {noun}."));
    } else {
        out.push_str(text);
    }
    out.push_str(&format!(
        "\n\nThe user attached {} {noun} to this message. Open each file to view it:\n",
        paths.len()
    ));
    for path in paths {
        out.push_str(&format!("- {path}\n"));
    }
    out.trim_end().to_string()
}

/// Short transcript-free label for a message that has images, e.g. for the tab preview.
pub fn attachments_label(count: usize) -> String {
    if count == 1 {
        "[1 image]".to_string()
    } else {
        format!("[{count} images]")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sniffs_supported_image_types_and_rejects_others() {
        assert_eq!(
            sniff_image(b"\x89PNG\r\n\x1a\nrest"),
            Some(("png", "image/png"))
        );
        assert_eq!(
            sniff_image(b"\xff\xd8\xff\xe0rest"),
            Some(("jpg", "image/jpeg"))
        );
        assert_eq!(sniff_image(b"GIF89a..."), Some(("gif", "image/gif")));
        assert_eq!(
            sniff_image(b"RIFF\x00\x00\x00\x00WEBPVP8 "),
            Some(("webp", "image/webp"))
        );
        assert_eq!(sniff_image(b"#!/bin/sh\nrm -rf /"), None);
        assert_eq!(sniff_image(b"<svg xmlns='x'/>"), None);
        assert_eq!(sniff_image(b""), None);
    }

    #[test]
    fn attachment_ids_cannot_escape_the_tab_folder() {
        assert!(is_safe_attachment_id("att_0123abcdef"));
        assert!(!is_safe_attachment_id("att_"));
        assert!(!is_safe_attachment_id("att_../../etc/passwd"));
        assert!(!is_safe_attachment_id("../att_00"));
        assert!(!is_safe_attachment_id("att_00.png"));
    }

    #[test]
    fn prompt_lists_image_paths_after_the_text() {
        let atts = vec![
            MessageAttachment {
                id: "att_1".to_string(),
                name: "att_1.png".to_string(),
                mime_type: "image/png".to_string(),
                bytes: 10,
                path: Some("/x/att_1.png".to_string()),
            },
            MessageAttachment {
                id: "att_2".to_string(),
                name: "att_2.jpg".to_string(),
                mime_type: "image/jpeg".to_string(),
                bytes: 20,
                path: Some("/x/att_2.jpg".to_string()),
            },
        ];
        let prompt = prompt_with_attachments("What is wrong here?", &atts);
        assert!(prompt.starts_with("What is wrong here?\n\n"));
        assert!(prompt.ends_with("- /x/att_1.png\n- /x/att_2.jpg"));

        let image_only = prompt_with_attachments("  ", &atts[..1]);
        assert!(image_only.ends_with("- /x/att_1.png"));
        assert!(image_only.len() > "- /x/att_1.png".len());

        assert_eq!(prompt_with_attachments("plain", &[]), "plain");
    }

    #[test]
    fn sweep_removes_only_old_unreferenced_uploads() {
        let dir = std::env::temp_dir().join(format!("agentsterm-att-sweep-{}", rand_hex(6)));
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("att_aa.png"), b"kept").unwrap();
        fs::write(dir.join("att_bb.png"), b"dropped").unwrap();
        let referenced: HashSet<String> = ["att_aa".to_string()].into_iter().collect();

        sweep_dir_older_than(&dir, &referenced, STALE_UPLOAD_AGE);
        assert!(
            dir.join("att_bb.png").exists(),
            "a fresh upload must survive"
        );

        sweep_dir_older_than(&dir, &referenced, Duration::ZERO);
        assert!(dir.join("att_aa.png").exists());
        assert!(!dir.join("att_bb.png").exists());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn count_unstaged_counts_only_unreferenced_files() {
        let dir = std::env::temp_dir().join(format!("agentsterm-att-count-{}", rand_hex(6)));
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("att_ref.png"), b"kept").unwrap();
        fs::write(dir.join("att_u1.png"), b"unstaged1").unwrap();
        fs::write(dir.join("att_u2.jpg"), b"unstaged2").unwrap();
        let referenced: HashSet<String> = ["att_ref".to_string()].into_iter().collect();

        assert_eq!(count_unstaged_in_dir(&dir, &referenced), 2);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn find_attachment_and_count_unstaged_reject_symlinks() {
        let dir = std::env::temp_dir().join(format!("agentsterm-att-sym-{}", rand_hex(6)));
        let att_dir = dir.join("attachments");
        fs::create_dir_all(&att_dir).unwrap();

        let secret = dir.join("secret.txt");
        fs::write(&secret, b"sensitive").unwrap();

        // Regular attachment is found.
        fs::write(att_dir.join("att_0123abcd.png"), b"\x89PNG\r\n\x1a\nok").unwrap();
        let found = find_attachment_in(&att_dir, "att_0123abcd").unwrap();
        assert_eq!(found.id, "att_0123abcd");

        // Symlinked attachment file is rejected.
        std::os::unix::fs::symlink(&secret, att_dir.join("att_deadbeef.png")).unwrap();
        assert!(find_attachment_in(&att_dir, "att_deadbeef").is_none());

        // Symlinked attachments directory itself is rejected.
        let sym_dir = dir.join("attachments_link");
        std::os::unix::fs::symlink(&att_dir, &sym_dir).unwrap();
        assert!(find_attachment_in(&sym_dir, "att_0123abcd").is_none());

        // Symlinks are ignored when counting unstaged uploads.
        let referenced = HashSet::new();
        assert_eq!(count_unstaged_in_dir(&att_dir, &referenced), 1);

        let _ = fs::remove_dir_all(&dir);
    }
}
