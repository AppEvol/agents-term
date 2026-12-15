//! Note-owned media storage (images and self-contained HTML artifacts) under
//! `$AGENTSTERM_HOME/reminders/media/`.
//!
//! Media files are stored with owner-only permissions (`0700` directory, `0600` files),
//! path-traversal guards (`is_safe_media_id`), and `O_NOFOLLOW` reads so notes remain
//! completely independent of chat tab lifecycles.

use std::collections::HashSet;
use std::fs::{self, OpenOptions};
use std::io::Read;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};

use crate::content::artifacts::{
    artifact_filename, is_safe_artifact_id, resolve_artifact_title, sha256_hex, ARTIFACT_MIME_TYPE,
};
use crate::content::attachments::sniff_image;
use crate::protocol::{HtmlArtifact, NoteMediaItem, NoteMediaKind};
use crate::sys::config::{ensure_dir_0700, is_safe_media_id, write_atomic_file};
use crate::sys::util::{now_ms, rand_hex};

/// Maximum media attachments (images + HTML artifacts combined) owned by a single note.
pub const MAX_MEDIA_PER_NOTE: usize = 16;
/// Maximum raw image upload size (8 MiB).
pub const MAX_NOTE_IMAGE_BYTES: usize = 8 * 1024 * 1024;
/// Maximum raw UTF-8 HTML artifact size (2 MiB).
pub const MAX_NOTE_HTML_BYTES: usize = 2 * 1024 * 1024;
/// HTTP JSON request body limit when uploading HTML as a JSON string.
pub const MAX_NOTE_HTML_REQUEST_BODY: usize = MAX_NOTE_HTML_BYTES * 2 + 64 * 1024;

const MAX_FILENAME_CHARS: usize = 120;

const IMAGE_EXTENSIONS: [(&str, &str); 5] = [
    ("png", "image/png"),
    ("jpg", "image/jpeg"),
    ("gif", "image/gif"),
    ("webp", "image/webp"),
    ("bmp", "image/bmp"),
];

const ALL_MEDIA_EXTENSIONS: [&str; 6] = ["html", "png", "jpg", "gif", "webp", "bmp"];

#[derive(Debug, PartialEq, Eq, thiserror::Error)]
pub enum MediaError {
    #[error("Media payload is empty")]
    Empty,
    #[error("Media payload exceeds maximum allowed size")]
    TooLarge,
    #[error("Unsupported media format")]
    UnsupportedType,
    #[error("HTML artifact payload must be valid UTF-8")]
    InvalidUtf8,
    #[error("Media not found")]
    NotFound,
    #[error("Invalid source tab or artifact identifier")]
    InvalidSource,
    #[error("{0}")]
    Io(String),
}

fn sanitize_image_name(raw: Option<&str>, media_id: &str, ext: &str) -> String {
    let fallback = format!("{media_id}.{ext}");
    let Some(name) = raw else {
        return fallback;
    };
    let base = name.rsplit(['/', '\\']).next().unwrap_or("").trim();
    let cleaned: String = base
        .chars()
        .filter(|c| !c.is_control() && *c != '/' && *c != '\\')
        .take(MAX_FILENAME_CHARS)
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() || trimmed == "." || trimmed == ".." {
        fallback
    } else {
        trimmed.to_string()
    }
}

fn generate_unique_media_id(dir: &Path) -> String {
    for _ in 0..8 {
        let candidate = format!("med_{}", rand_hex(8));
        let exists = ALL_MEDIA_EXTENSIONS
            .iter()
            .any(|ext| dir.join(format!("{candidate}.{ext}")).exists());
        if !exists {
            return candidate;
        }
    }
    format!("med_{}", rand_hex(12))
}

fn extension_for_mime(mime: &str) -> Option<&'static str> {
    if mime.eq_ignore_ascii_case(ARTIFACT_MIME_TYPE) {
        return Some("html");
    }
    IMAGE_EXTENSIONS
        .iter()
        .find(|(_, m)| m.eq_ignore_ascii_case(mime))
        .map(|(ext, _)| *ext)
}

fn read_regular_file_capped(path: &Path, max_bytes: usize) -> Result<Vec<u8>, MediaError> {
    let lmeta = fs::symlink_metadata(path).map_err(|err| {
        if err.kind() == std::io::ErrorKind::NotFound {
            MediaError::NotFound
        } else {
            MediaError::Io(err.to_string())
        }
    })?;
    if lmeta.file_type().is_symlink() || !lmeta.is_file() {
        return Err(MediaError::NotFound);
    }
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
        .map_err(|err| {
            if err.kind() == std::io::ErrorKind::NotFound {
                MediaError::NotFound
            } else {
                MediaError::Io(err.to_string())
            }
        })?;
    let fmeta = file.metadata().map_err(|e| MediaError::Io(e.to_string()))?;
    if !fmeta.is_file() {
        return Err(MediaError::NotFound);
    }
    if fmeta.len() > max_bytes as u64 {
        return Err(MediaError::TooLarge);
    }
    let mut bytes = Vec::with_capacity(fmeta.len() as usize);
    let mut limited = file.take((max_bytes as u64).saturating_add(1));
    limited
        .read_to_end(&mut bytes)
        .map_err(|e| MediaError::Io(e.to_string()))?;
    if bytes.len() > max_bytes {
        return Err(MediaError::TooLarge);
    }
    Ok(bytes)
}

fn verify_media_dir_not_symlink(dir: &Path) -> bool {
    fs::symlink_metadata(dir)
        .map(|m| !m.file_type().is_symlink() && m.is_dir())
        .unwrap_or(false)
}

/// Validates and stores raw image bytes into `dir` with mode `0600` (directory `0700`).
pub fn save_image_in(
    dir: &Path,
    bytes: &[u8],
    original_name: Option<&str>,
) -> Result<NoteMediaItem, MediaError> {
    if bytes.is_empty() {
        return Err(MediaError::Empty);
    }
    if bytes.len() > MAX_NOTE_IMAGE_BYTES {
        return Err(MediaError::TooLarge);
    }
    let (ext, mime) = sniff_image(bytes).ok_or(MediaError::UnsupportedType)?;
    ensure_dir_0700(dir).map_err(|e| MediaError::Io(e.to_string()))?;

    let id = generate_unique_media_id(dir);
    let path = dir.join(format!("{id}.{ext}"));
    write_atomic_file(&path, bytes, 0o600).map_err(|e| MediaError::Io(e.to_string()))?;

    Ok(NoteMediaItem {
        name: sanitize_image_name(original_name, &id, ext),
        id,
        kind: NoteMediaKind::Image,
        title: None,
        mime_type: mime.to_string(),
        bytes: bytes.len() as u64,
        sha256: sha256_hex(bytes),
        created_at: now_ms(),
    })
}

/// Stages existing media bytes from the phone onto the host's temporary checkout media directory,
/// preserving `item.id`.
pub fn stage_media_in(dir: &Path, item: &NoteMediaItem, bytes: &[u8]) -> Result<(), MediaError> {
    if !is_safe_media_id(&item.id) {
        return Err(MediaError::InvalidSource);
    }
    if bytes.is_empty() {
        return Err(MediaError::Empty);
    }
    let ext = match item.kind {
        NoteMediaKind::Image => {
            if bytes.len() > MAX_NOTE_IMAGE_BYTES {
                return Err(MediaError::TooLarge);
            }
            sniff_image(bytes)
                .map(|(ext, _)| ext)
                .ok_or(MediaError::UnsupportedType)?
        }
        NoteMediaKind::HtmlArtifact => {
            if bytes.len() > MAX_NOTE_HTML_BYTES {
                return Err(MediaError::TooLarge);
            }
            if std::str::from_utf8(bytes).is_err() {
                return Err(MediaError::InvalidUtf8);
            }
            "html"
        }
    };
    ensure_dir_0700(dir).map_err(|e| MediaError::Io(e.to_string()))?;
    let path = dir.join(format!("{}.{ext}", item.id));
    write_atomic_file(&path, bytes, 0o600).map_err(|e| MediaError::Io(e.to_string()))?;
    Ok(())
}

/// Validates UTF-8 HTML bytes and stores them into `dir` with mode `0600` (directory `0700`).
pub fn save_html_in(
    dir: &Path,
    html_bytes: &[u8],
    title: Option<&str>,
) -> Result<NoteMediaItem, MediaError> {
    let html = std::str::from_utf8(html_bytes).map_err(|_| MediaError::InvalidUtf8)?;
    if html.trim().is_empty() {
        return Err(MediaError::Empty);
    }
    if html_bytes.len() > MAX_NOTE_HTML_BYTES {
        return Err(MediaError::TooLarge);
    }
    ensure_dir_0700(dir).map_err(|e| MediaError::Io(e.to_string()))?;

    let id = generate_unique_media_id(dir);
    let resolved_title = resolve_artifact_title(title, html);
    let path = dir.join(format!("{id}.html"));
    write_atomic_file(&path, html_bytes, 0o600).map_err(|e| MediaError::Io(e.to_string()))?;

    Ok(NoteMediaItem {
        name: artifact_filename(&resolved_title, &id),
        id,
        kind: NoteMediaKind::HtmlArtifact,
        title: Some(resolved_title),
        mime_type: ARTIFACT_MIME_TYPE.to_string(),
        bytes: html_bytes.len() as u64,
        sha256: sha256_hex(html_bytes),
        created_at: now_ms(),
    })
}

/// Copies an existing tab HTML artifact from `source_artifacts_dir` into `media_dir` so the note
/// owns an independent copy that survives tab deletion.
pub fn copy_tab_artifact_in(
    media_dir: &Path,
    source_artifacts_dir: &Path,
    artifact_id: &str,
    title_override: Option<&str>,
) -> Result<NoteMediaItem, MediaError> {
    if !is_safe_artifact_id(artifact_id) {
        return Err(MediaError::InvalidSource);
    }
    if !verify_media_dir_not_symlink(source_artifacts_dir) {
        return Err(MediaError::NotFound);
    }
    let html_path = source_artifacts_dir.join(format!("{artifact_id}.html"));
    let html_bytes = read_regular_file_capped(&html_path, MAX_NOTE_HTML_BYTES)?;

    let explicit_title = title_override
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let fallback_meta_title = if explicit_title.is_none() {
        let meta_path = source_artifacts_dir.join(format!("{artifact_id}.json"));
        read_regular_file_capped(&meta_path, 64 * 1024)
            .ok()
            .and_then(|raw| serde_json::from_slice::<HtmlArtifact>(&raw).ok())
            .filter(|meta| meta.id == artifact_id)
            .map(|meta| meta.title)
            .filter(|t| !t.trim().is_empty())
    } else {
        None
    };
    let effective_title = explicit_title.or(fallback_meta_title);
    save_html_in(media_dir, &html_bytes, effective_title.as_deref())
}

/// Resolves the expected on-disk path for `item` inside `dir`, guarded by `is_safe_media_id`.
pub fn media_file_path_in(dir: &Path, item: &NoteMediaItem) -> Option<PathBuf> {
    if !is_safe_media_id(&item.id) {
        return None;
    }
    let ext = match item.kind {
        NoteMediaKind::HtmlArtifact => "html",
        NoteMediaKind::Image => extension_for_mime(&item.mime_type)?,
    };
    Some(dir.join(format!("{}.{ext}", item.id)))
}

/// Safely reads the bytes of `item` from `dir`, defeating path traversal and symlinks.
pub fn read_media_in(dir: &Path, item: &NoteMediaItem) -> Option<Vec<u8>> {
    if !verify_media_dir_not_symlink(dir) {
        return None;
    }
    let path = media_file_path_in(dir, item)?;
    let max_bytes = match item.kind {
        NoteMediaKind::Image => MAX_NOTE_IMAGE_BYTES,
        NoteMediaKind::HtmlArtifact => MAX_NOTE_HTML_BYTES,
    };
    read_regular_file_capped(&path, max_bytes).ok()
}

/// Safely locates and reads a media file in `dir` solely by `media_id`.
#[cfg(test)]
pub fn read_media_by_id_in(
    dir: &Path,
    media_id: &str,
) -> Option<(NoteMediaKind, &'static str, Vec<u8>)> {
    if !is_safe_media_id(media_id) || !verify_media_dir_not_symlink(dir) {
        return None;
    }
    let html_path = dir.join(format!("{media_id}.html"));
    if let Ok(bytes) = read_regular_file_capped(&html_path, MAX_NOTE_HTML_BYTES) {
        return Some((NoteMediaKind::HtmlArtifact, ARTIFACT_MIME_TYPE, bytes));
    }
    for (ext, mime) in IMAGE_EXTENSIONS {
        let img_path = dir.join(format!("{media_id}.{ext}"));
        if let Ok(bytes) = read_regular_file_capped(&img_path, MAX_NOTE_IMAGE_BYTES) {
            return Some((NoteMediaKind::Image, mime, bytes));
        }
    }
    None
}

/// Safely deletes any backing file for `media_id` inside `dir` (no-op on unsafe IDs or missing files).
pub fn delete_media_file_in(dir: &Path, media_id: &str) {
    if !is_safe_media_id(media_id) || !verify_media_dir_not_symlink(dir) {
        return;
    }
    for ext in ALL_MEDIA_EXTENSIONS {
        let path = dir.join(format!("{media_id}.{ext}"));
        if let Ok(meta) = fs::symlink_metadata(&path) {
            if !meta.file_type().is_symlink() && meta.is_file() {
                let _ = fs::remove_file(&path);
            }
        }
    }
}

/// Removes orphan media files inside `dir` whose `med_*` stem is not in `referenced_ids`.
pub fn sweep_orphan_media_in(dir: &Path, referenced_ids: &HashSet<String>) -> usize {
    if !verify_media_dir_not_symlink(dir) {
        return 0;
    }
    let Ok(entries) = fs::read_dir(dir) else {
        return 0;
    };
    let mut removed = 0usize;
    for entry in entries.flatten() {
        let Ok(ft) = entry.file_type() else {
            continue;
        };
        if ft.is_symlink() || !ft.is_file() {
            continue;
        }
        let path = entry.path();
        let Some(stem) = path.file_stem().and_then(|s| s.to_str()) else {
            continue;
        };
        if !is_safe_media_id(stem) || referenced_ids.contains(stem) {
            continue;
        }
        if fs::remove_file(&path).is_ok() {
            removed += 1;
        }
    }
    removed
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    const TINY_PNG: &[u8] = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDRfake-png-body";

    #[test]
    fn save_read_and_delete_image_with_owner_only_permissions() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-note-media-img");
        let media_dir = tmp.join("media");

        let item = save_image_in(&media_dir, TINY_PNG, Some("../../camp/flyer.png")).unwrap();
        assert!(is_safe_media_id(&item.id));
        assert_eq!(item.kind, NoteMediaKind::Image);
        assert_eq!(item.mime_type, "image/png");
        assert_eq!(item.name, "flyer.png");
        assert_eq!(item.bytes, TINY_PNG.len() as u64);
        assert_eq!(item.sha256, sha256_hex(TINY_PNG));

        let dir_mode = fs::symlink_metadata(&media_dir)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(dir_mode, 0o700);

        let file_path = media_file_path_in(&media_dir, &item).unwrap();
        let file_mode = fs::symlink_metadata(&file_path)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(file_mode, 0o600);

        assert_eq!(read_media_in(&media_dir, &item).as_deref(), Some(TINY_PNG));
        let (kind, mime, bytes) = read_media_by_id_in(&media_dir, &item.id).unwrap();
        assert_eq!(kind, NoteMediaKind::Image);
        assert_eq!(mime, "image/png");
        assert_eq!(bytes, TINY_PNG);

        delete_media_file_in(&media_dir, &item.id);
        assert!(read_media_in(&media_dir, &item).is_none());
    }

    #[test]
    fn image_validation_rejects_empty_oversized_and_non_images() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-note-media-val");
        let media_dir = tmp.join("media");

        assert_eq!(save_image_in(&media_dir, b"", None), Err(MediaError::Empty));
        assert_eq!(
            save_image_in(&media_dir, b"<svg xmlns='http://example'/>", None),
            Err(MediaError::UnsupportedType)
        );
        let huge = vec![0x89u8; MAX_NOTE_IMAGE_BYTES + 1];
        assert_eq!(
            save_image_in(&media_dir, &huge, None),
            Err(MediaError::TooLarge)
        );
    }

    #[test]
    fn html_save_and_copy_from_tab_artifact_survives_tab_deletion() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-note-media-html");
        let media_dir = tmp.join("reminders_media");
        let tab_art_dir = tmp.join("tab_artifacts");
        fs::create_dir_all(&tab_art_dir).unwrap();

        let html = "<!doctype html><html><head><title>Camp Schedule &amp; Map</title></head><body>Hi</body></html>";
        let direct = save_html_in(&media_dir, html.as_bytes(), None).unwrap();
        assert_eq!(direct.kind, NoteMediaKind::HtmlArtifact);
        assert_eq!(direct.title.as_deref(), Some("Camp Schedule & Map"));
        assert_eq!(direct.mime_type, "text/html");
        assert_eq!(
            read_media_in(&media_dir, &direct).as_deref(),
            Some(html.as_bytes())
        );

        assert_eq!(
            save_html_in(&media_dir, &[0xff, 0xfe], None),
            Err(MediaError::InvalidUtf8)
        );
        assert_eq!(
            save_html_in(&media_dir, b"   \n\t ", None),
            Err(MediaError::Empty)
        );

        // Stage a tab artifact and copy it into note-owned storage.
        let art_id = "art_0123abcd";
        fs::write(tab_art_dir.join(format!("{art_id}.html")), html.as_bytes()).unwrap();
        let art_meta = HtmlArtifact {
            id: art_id.to_string(),
            tab_id: "tab_1".to_string(),
            message_id: None,
            title: "Original Tab Title".to_string(),
            mime_type: "text/html".to_string(),
            bytes: html.len() as u64,
            sha256: Some(sha256_hex(html.as_bytes())),
            created_at: 1000,
            updated_at: None,
            gist_id: None,
            gist_url: None,
        };
        fs::write(
            tab_art_dir.join(format!("{art_id}.json")),
            serde_json::to_vec(&art_meta).unwrap(),
        )
        .unwrap();

        let copied = copy_tab_artifact_in(&media_dir, &tab_art_dir, art_id, None).unwrap();
        assert_eq!(copied.title.as_deref(), Some("Original Tab Title"));

        // Deleting the source tab artifact directory must leave the note's copy intact.
        fs::remove_dir_all(&tab_art_dir).unwrap();
        assert_eq!(
            read_media_in(&media_dir, &copied).as_deref(),
            Some(html.as_bytes())
        );
    }

    #[test]
    fn traversal_symlinks_and_orphan_sweep_are_guarded() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-note-media-sec");
        let media_dir = tmp.join("media");
        fs::create_dir_all(&media_dir).unwrap();

        let secret = tmp.join("secret.txt");
        fs::write(&secret, b"top-secret").unwrap();

        let kept = save_image_in(&media_dir, TINY_PNG, None).unwrap();
        let orphan = save_image_in(&media_dir, TINY_PNG, None).unwrap();

        // Symlinked file inside media dir must never be read or deleted.
        std::os::unix::fs::symlink(&secret, media_dir.join("med_deadbeef.html")).unwrap();
        assert!(read_media_by_id_in(&media_dir, "med_deadbeef").is_none());
        assert!(read_media_by_id_in(&media_dir, "../secret").is_none());

        // Symlinked media directory itself is rejected.
        let sym_dir = tmp.join("media_sym");
        std::os::unix::fs::symlink(&media_dir, &sym_dir).unwrap();
        assert!(read_media_in(&sym_dir, &kept).is_none());

        let referenced: HashSet<String> = [kept.id.clone()].into_iter().collect();
        let removed = sweep_orphan_media_in(&media_dir, &referenced);
        assert_eq!(removed, 1);
        assert!(read_media_in(&media_dir, &kept).is_some());
        assert!(read_media_in(&media_dir, &orphan).is_none());
        assert!(secret.exists());
    }
}
