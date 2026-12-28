//! Image and file attachments for chat messages.
//!
//! The app uploads each attachment to a private per-tab folder before sending the message that
//! references it. The agent is then handed the file path in its prompt and opens the file
//! itself, which works the same way for every agent CLI.

use std::collections::HashSet;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::time::{Duration, SystemTime};

use axum::body::{Body, HttpBody};
use tokio::io::AsyncWriteExt;

use crate::protocol::{ChatMessage, MessageAttachment, TabRecord};
use crate::sys::config::{ensure_dir_0700, tab_attachments_dir};
use crate::sys::util::rand_hex;

pub const MAX_ATTACHMENT_BYTES: usize = 500 * 1024 * 1024;
pub const MAX_ATTACHMENTS_PER_MESSAGE: usize = 8;
/// Maximum unreferenced (uploaded-but-unsent) attachment files allowed per tab at one time.
pub const MAX_UNSTAGED_ATTACHMENTS_PER_TAB: usize = 32;
/// Uploads that no message references are removed after this long.
const STALE_UPLOAD_AGE: Duration = Duration::from_secs(24 * 60 * 60);
/// Maximum length of the sanitized client filename stored on disk and returned to clients.
const MAX_SANITIZED_FILENAME_LEN: usize = 96;
const SNIFF_HEADER_LEN: usize = 32;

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
    #[error("Too many unsent staged attachments for this tab")]
    TooManyStaged,
    #[error("{0}")]
    Io(String),
}

/// An opened staged attachment file ready to be streamed to the caller.
pub struct OpenedAttachment {
    pub mime_type: String,
    pub name: String,
    pub is_image: bool,
    pub len: u64,
    pub file: File,
}

pub fn supported_mime_types() -> Vec<&'static str> {
    IMAGE_TYPES.iter().map(|(_, mime)| *mime).collect()
}

pub fn is_image_mime(mime: &str) -> bool {
    IMAGE_TYPES
        .iter()
        .any(|(_, m)| m.eq_ignore_ascii_case(mime))
}

/// Identifies the image type from the file's leading bytes. The type the client claims is
/// never trusted.
pub fn sniff_image(bytes: &[u8]) -> Option<(&'static str, &'static str)> {
    use crate::sys::security_checks::{sniff_image_kind, ImageKind};

    let idx = match sniff_image_kind(bytes)? {
        ImageKind::Png => 0,
        ImageKind::Jpg => 1,
        ImageKind::Gif => 2,
        ImageKind::Webp => 3,
        ImageKind::Bmp => 4,
    };
    Some(IMAGE_TYPES[idx])
}

pub fn is_safe_attachment_id(id: &str) -> bool {
    id.strip_prefix("att_")
        .map(|hex| !hex.is_empty() && hex.len() <= 64 && hex.bytes().all(|b| b.is_ascii_hexdigit()))
        .unwrap_or(false)
}

/// Extracts the `att_<hex>` attachment id from an on-disk filename (`att_<hex>.<ext>`,
/// `att_<hex>_<name>`, or bare `att_<hex>`).
pub fn attachment_id_from_filename(filename: &str) -> Option<&str> {
    let rest = filename.strip_prefix("att_")?;
    let hex_len = rest.bytes().take_while(|b| b.is_ascii_hexdigit()).count();
    if hex_len == 0 || hex_len > 64 {
        return None;
    }
    match rest.as_bytes().get(hex_len) {
        None | Some(b'.') | Some(b'_') => Some(&filename[..4 + hex_len]),
        Some(_) => None,
    }
}

/// Sanitizes an optional client-supplied filename into a safe ASCII basename suitable for
/// appending to an attachment id on disk. Returns `None` when nothing usable remains.
pub fn sanitize_attachment_filename(raw: Option<&str>) -> Option<String> {
    let raw = raw?.trim();
    if raw.is_empty() {
        return None;
    }
    let basename = raw
        .rsplit(['/', '\\'])
        .find(|seg| !seg.trim().is_empty())?
        .trim();

    let mut cleaned = String::with_capacity(basename.len().min(MAX_SANITIZED_FILENAME_LEN));
    let mut prev_dot = false;
    for ch in basename.chars() {
        let out = if ch.is_ascii_alphanumeric() || ch == '-' || ch == '_' {
            prev_dot = false;
            ch
        } else if ch == '.' {
            if prev_dot {
                continue;
            }
            prev_dot = true;
            '.'
        } else {
            prev_dot = false;
            '_'
        };
        cleaned.push(out);
    }

    let trimmed = cleaned.trim_start_matches('.').trim_end_matches('.');
    if trimmed.is_empty() || !trimmed.bytes().any(|b| b.is_ascii_alphanumeric()) {
        return None;
    }

    let bounded = truncate_preserving_ext(trimmed, MAX_SANITIZED_FILENAME_LEN);
    if bounded.is_empty() || !bounded.bytes().any(|b| b.is_ascii_alphanumeric()) {
        return None;
    }
    Some(bounded)
}

fn truncate_preserving_ext(name: &str, max_len: usize) -> String {
    if name.len() <= max_len {
        return name.to_string();
    }
    if let Some((stem, ext)) = name.rsplit_once('.') {
        let valid_ext =
            !ext.is_empty() && ext.len() <= 16 && ext.bytes().all(|b| b.is_ascii_alphanumeric());
        if valid_ext && max_len > ext.len() + 2 {
            let max_stem = max_len - ext.len() - 1;
            let short_stem = stem[..stem.len().min(max_stem)].trim_end_matches('.');
            if !short_stem.is_empty() {
                return format!("{short_stem}.{ext}");
            }
        }
    }
    name[..max_len].trim_end_matches('.').to_string()
}

fn is_image_extension_for(ext: &str, canonical_ext: &str) -> bool {
    ext.eq_ignore_ascii_case(canonical_ext)
        || (canonical_ext == "jpg" && ext.eq_ignore_ascii_case("jpeg"))
}

fn mime_for_extension(ext: &str) -> &'static str {
    match ext.to_ascii_lowercase().as_str() {
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "bmp" => "image/bmp",
        "svg" => "image/svg+xml",
        "heic" => "image/heic",
        "heif" => "image/heif",
        "tif" | "tiff" => "image/tiff",
        "ico" => "image/x-icon",
        "pdf" => "application/pdf",
        "txt" | "log" | "env" | "ini" | "cfg" | "conf" => "text/plain",
        "md" | "markdown" => "text/markdown",
        "csv" => "text/csv",
        "tsv" => "text/tab-separated-values",
        "json" | "jsonl" | "ndjson" => "application/json",
        "xml" => "application/xml",
        "yaml" | "yml" => "application/yaml",
        "toml" => "application/toml",
        "html" | "htm" => "text/html",
        "css" => "text/css",
        "js" | "mjs" | "cjs" => "text/javascript",
        "ts" | "tsx" | "jsx" => "text/plain",
        "py" | "rs" | "kt" | "kts" | "java" | "go" | "c" | "h" | "cpp" | "hpp" | "sh" | "bash"
        | "zsh" | "sql" | "rb" | "php" | "swift" => "text/plain",
        "zip" => "application/zip",
        "gz" | "tgz" => "application/gzip",
        "tar" => "application/x-tar",
        "7z" => "application/x-7z-compressed",
        "rar" => "application/vnd.rar",
        "doc" => "application/msword",
        "docx" => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" => "application/vnd.ms-excel",
        "xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" => "application/vnd.ms-powerpoint",
        "pptx" => "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "rtf" => "application/rtf",
        "odt" => "application/vnd.oasis.opendocument.text",
        "ods" => "application/vnd.oasis.opendocument.spreadsheet",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "ogg" => "audio/ogg",
        "m4a" => "audio/mp4",
        "flac" => "audio/flac",
        "mp4" => "video/mp4",
        "mov" => "video/quicktime",
        "webm" => "video/webm",
        "mkv" => "video/x-matroska",
        "avi" => "video/x-msvideo",
        "3gp" => "video/3gpp",
        _ => "application/octet-stream",
    }
}

/// Maps a file name's extension to a MIME type when magic bytes did not match a verified image.
/// Never assigns one of the verified `IMAGE_TYPES` MIME types to non-image bytes.
fn non_image_mime_for_filename(name: &str) -> &'static str {
    let Some((_, ext)) = name.rsplit_once('.') else {
        return "application/octet-stream";
    };
    let mime = mime_for_extension(ext);
    if is_image_mime(mime) {
        "application/octet-stream"
    } else {
        mime
    }
}

fn fallback_ext_for_content_type(content_type: Option<&str>) -> &'static str {
    let Some(raw) = content_type else {
        return "bin";
    };
    let mime = raw
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    match mime.as_str() {
        "application/pdf" => "pdf",
        "text/plain" => "txt",
        "text/markdown" => "md",
        "text/csv" => "csv",
        "application/json" => "json",
        "application/xml" | "text/xml" => "xml",
        "text/html" => "html",
        "application/zip" => "zip",
        "application/gzip" => "gz",
        "application/x-tar" => "tar",
        "audio/mpeg" => "mp3",
        "audio/wav" => "wav",
        "audio/mp4" | "audio/x-m4a" => "m4a",
        "video/mp4" => "mp4",
        "video/quicktime" => "mov",
        "video/webm" => "webm",
        "video/x-matroska" => "mkv",
        "video/3gpp" => "3gp",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" => "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" => "pptx",
        _ => "bin",
    }
}

fn display_name_from_disk_name(id: &str, disk_name: &str) -> String {
    if let Some(suffix) = disk_name
        .strip_prefix(id)
        .and_then(|rest| rest.strip_prefix('_'))
    {
        if !suffix.is_empty() {
            return suffix.to_string();
        }
    }
    disk_name.to_string()
}

fn describe(id: &str, name: String, mime: &str, bytes: u64, path: &Path) -> MessageAttachment {
    MessageAttachment {
        id: id.to_string(),
        name,
        mime_type: mime.to_string(),
        bytes,
        path: Some(path.to_string_lossy().into_owned()),
    }
}

fn resolve_staged_metadata(
    id: &str,
    header: &[u8],
    filename: Option<&str>,
    content_type: Option<&str>,
) -> (String, String, &'static str) {
    let sanitized = sanitize_attachment_filename(filename);
    if let Some((img_ext, img_mime)) = sniff_image(header) {
        match sanitized {
            Some(clean) => {
                let display = match clean.rsplit_once('.') {
                    Some((_, ext)) if is_image_extension_for(ext, img_ext) => clean,
                    Some((stem, _)) if !stem.is_empty() => {
                        let max_stem = MAX_SANITIZED_FILENAME_LEN.saturating_sub(img_ext.len() + 1);
                        let short_stem = stem[..stem.len().min(max_stem)].trim_end_matches('.');
                        if short_stem.is_empty() {
                            format!("{id}.{img_ext}")
                        } else {
                            format!("{short_stem}.{img_ext}")
                        }
                    }
                    _ => {
                        let max_stem = MAX_SANITIZED_FILENAME_LEN.saturating_sub(img_ext.len() + 1);
                        let short_stem = clean[..clean.len().min(max_stem)].trim_end_matches('.');
                        format!("{short_stem}.{img_ext}")
                    }
                };
                let disk = if display.starts_with(&format!("{id}.")) {
                    display.clone()
                } else {
                    format!("{id}_{display}")
                };
                (disk, display, img_mime)
            }
            None => {
                let name = format!("{id}.{img_ext}");
                (name.clone(), name, img_mime)
            }
        }
    } else {
        match sanitized {
            Some(clean) => {
                let mime = non_image_mime_for_filename(&clean);
                let disk = format!("{id}_{clean}");
                (disk, clean, mime)
            }
            None => {
                let ext = fallback_ext_for_content_type(content_type);
                let mime = mime_for_extension(ext);
                let name = format!("{id}.{ext}");
                (name.clone(), name, mime)
            }
        }
    }
}

/// Removes an in-progress upload temp file if the stream fails, exceeds the size cap, or is
/// cancelled mid-request.
struct TempFileCleanup {
    path: Option<PathBuf>,
}

impl TempFileCleanup {
    fn new(path: PathBuf) -> Self {
        Self { path: Some(path) }
    }

    fn disarm(&mut self) {
        self.path = None;
    }
}

impl Drop for TempFileCleanup {
    fn drop(&mut self) {
        if let Some(path) = self.path.take() {
            let _ = fs::remove_file(path);
        }
    }
}

fn prepare_streaming_temp_file(
    tab_id: &str,
    referenced: &HashSet<String>,
) -> Result<(PathBuf, PathBuf, File), StageError> {
    sweep_stale_uploads(tab_id, referenced);
    check_unstaged_quota(tab_id, referenced)?;
    let dir = tab_attachments_dir(tab_id).ok_or_else(|| StageError::Io("Invalid tab".into()))?;
    ensure_dir_0700(&dir).map_err(|e| StageError::Io(e.to_string()))?;
    let tmp_path = dir.join(format!(".att_upload_{}.tmp", rand_hex(8)));
    let file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&tmp_path)
        .map_err(|e| StageError::Io(e.to_string()))?;
    Ok((dir, tmp_path, file))
}

/// Writes an uploaded image or file into the tab's attachment folder and returns its description.
/// The attachment id prefix is always generated here and an existing file is never replaced.
#[cfg(feature = "bench-support")]
pub(crate) fn stage_attachment(
    tab_id: &str,
    bytes: &[u8],
    filename: Option<&str>,
    content_type: Option<&str>,
) -> Result<MessageAttachment, StageError> {
    if bytes.is_empty() {
        return Err(StageError::Empty);
    }
    if bytes.len() > MAX_ATTACHMENT_BYTES {
        return Err(StageError::TooLarge);
    }
    let dir = tab_attachments_dir(tab_id).ok_or_else(|| StageError::Io("Invalid tab".into()))?;
    ensure_dir_0700(&dir).map_err(|e| StageError::Io(e.to_string()))?;

    let id = format!("att_{}", rand_hex(8));
    let (disk_name, display_name, mime) =
        resolve_staged_metadata(&id, bytes, filename, content_type);

    let path = dir.join(&disk_name);
    let written = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&path)
        .and_then(|mut file| std::io::Write::write_all(&mut file, bytes));
    if let Err(err) = written {
        let _ = fs::remove_file(&path);
        return Err(StageError::Io(err.to_string()));
    }
    Ok(describe(&id, display_name, mime, bytes.len() as u64, &path))
}

/// Streams an HTTP request body directly to disk inside the tab's attachment folder, bounding
/// memory to a single chunk regardless of file size.
pub async fn stage_attachment_stream_async(
    tab_id: String,
    body: Body,
    filename: Option<String>,
    content_type: Option<String>,
    referenced: HashSet<String>,
) -> Result<MessageAttachment, StageError> {
    stage_attachment_stream_with_limit(
        tab_id,
        body,
        filename,
        content_type,
        referenced,
        MAX_ATTACHMENT_BYTES,
    )
    .await
}

async fn stage_attachment_stream_with_limit(
    tab_id: String,
    mut body: Body,
    filename: Option<String>,
    content_type: Option<String>,
    referenced: HashSet<String>,
    max_bytes: usize,
) -> Result<MessageAttachment, StageError> {
    let (dir, tmp_path, std_file) =
        tokio::task::spawn_blocking(move || prepare_streaming_temp_file(&tab_id, &referenced))
            .await
            .map_err(|e| StageError::Io(e.to_string()))??;

    let mut cleanup = TempFileCleanup::new(tmp_path.clone());
    let mut async_file = tokio::fs::File::from_std(std_file);
    let mut header = [0u8; SNIFF_HEADER_LEN];
    let mut header_len = 0usize;
    let mut total_bytes = 0usize;

    while let Some(frame_res) = std::future::poll_fn(|cx| Pin::new(&mut body).poll_frame(cx)).await
    {
        let frame = frame_res.map_err(|e| StageError::Io(e.to_string()))?;
        let Ok(chunk) = frame.into_data() else {
            continue;
        };
        if chunk.is_empty() {
            continue;
        }
        total_bytes = total_bytes.saturating_add(chunk.len());
        if total_bytes > max_bytes {
            drop(async_file);
            return Err(StageError::TooLarge);
        }
        if header_len < SNIFF_HEADER_LEN {
            let take = (SNIFF_HEADER_LEN - header_len).min(chunk.len());
            header[header_len..header_len + take].copy_from_slice(&chunk[..take]);
            header_len += take;
        }
        async_file
            .write_all(&chunk)
            .await
            .map_err(|e| StageError::Io(e.to_string()))?;
    }

    if total_bytes == 0 {
        drop(async_file);
        return Err(StageError::Empty);
    }

    async_file
        .flush()
        .await
        .map_err(|e| StageError::Io(e.to_string()))?;
    drop(async_file);

    let id = format!("att_{}", rand_hex(8));
    let (disk_name, display_name, mime) = resolve_staged_metadata(
        &id,
        &header[..header_len],
        filename.as_deref(),
        content_type.as_deref(),
    );
    let final_path = dir.join(&disk_name);
    let tmp_for_link = tmp_path.clone();
    let final_for_link = final_path.clone();
    tokio::task::spawn_blocking(move || {
        fs::hard_link(&tmp_for_link, &final_for_link)?;
        let _ = fs::remove_file(&tmp_for_link);
        Ok::<(), std::io::Error>(())
    })
    .await
    .map_err(|e| StageError::Io(e.to_string()))?
    .map_err(|e| StageError::Io(e.to_string()))?;

    cleanup.disarm();
    Ok(describe(
        &id,
        display_name,
        mime,
        total_bytes as u64,
        &final_path,
    ))
}

pub(crate) fn find_attachment_in(dir: &Path, id: &str) -> Option<MessageAttachment> {
    if !is_safe_attachment_id(id) {
        return None;
    }
    let dir_meta = fs::symlink_metadata(dir).ok()?;
    if dir_meta.file_type().is_symlink() || !dir_meta.is_dir() {
        return None;
    }
    let entries = fs::read_dir(dir).ok()?;
    let mut matched: Option<(String, PathBuf)> = None;
    for entry in entries.flatten() {
        let os_name = entry.file_name();
        let Some(disk_name) = os_name.to_str() else {
            continue;
        };
        if attachment_id_from_filename(disk_name) != Some(id) {
            continue;
        }
        let candidate = (disk_name.to_string(), entry.path());
        if matched.as_ref().is_none_or(|(best, _)| candidate.0 < *best) {
            matched = Some(candidate);
        }
    }
    let (disk_name, path) = matched?;
    let lmeta = fs::symlink_metadata(&path).ok()?;
    if lmeta.file_type().is_symlink() || !lmeta.is_file() {
        return None;
    }
    // Open with O_NOFOLLOW to defeat symlink swaps and verify the opened inode is a regular file.
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&path)
        .ok()?;
    let fmeta = file.metadata().ok()?;
    if !fmeta.is_file() {
        return None;
    }
    let display_name = display_name_from_disk_name(id, &disk_name);
    let mut header = [0u8; 32];
    let n = file.read(&mut header).unwrap_or(0);
    let mime = sniff_image(&header[..n])
        .map(|(_, m)| m)
        .unwrap_or_else(|| non_image_mime_for_filename(&display_name));
    Some(describe(id, display_name, mime, fmeta.len(), &path))
}

/// Finds a staged attachment of a tab by id.
fn find_attachment(tab_id: &str, id: &str) -> Option<MessageAttachment> {
    let dir = tab_attachments_dir(tab_id)?;
    find_attachment_in(&dir, id)
}

/// Locates a staged attachment and opens its file handle on Tokio's blocking pool for streaming.
pub async fn open_attachment_async(
    tab_id: String,
    attachment_id: String,
) -> Option<OpenedAttachment> {
    tokio::task::spawn_blocking(move || open_attachment(&tab_id, &attachment_id))
        .await
        .ok()
        .flatten()
}

fn open_attachment(tab_id: &str, attachment_id: &str) -> Option<OpenedAttachment> {
    let found = find_attachment(tab_id, attachment_id)?;
    let path = found.path.as_deref()?;
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
        .ok()?;
    let meta = file.metadata().ok()?;
    if !meta.is_file() {
        return None;
    }
    let mut header = [0u8; SNIFF_HEADER_LEN];
    let n = file.read(&mut header).ok()?;
    file.seek(SeekFrom::Start(0)).ok()?;
    let is_image = sniff_image(&header[..n]).is_some();
    Some(OpenedAttachment {
        mime_type: found.mime_type,
        name: found.name,
        is_image,
        len: meta.len(),
        file,
    })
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
            .ok_or_else(|| format!("Attachment not found: {id}. Attach the file again."))?;
        resolved.push(found);
    }
    if resolved.len() > MAX_ATTACHMENTS_PER_MESSAGE {
        return Err(format!(
            "A message can have at most {MAX_ATTACHMENTS_PER_MESSAGE} attachments"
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
    let ids: HashSet<&str> = attachments
        .iter()
        .map(|a| a.id.as_str())
        .filter(|id| is_safe_attachment_id(id))
        .collect();
    if ids.is_empty() {
        return;
    }
    let Ok(entries) = fs::read_dir(&dir) else {
        return;
    };
    for entry in entries.flatten() {
        let Ok(ft) = entry.file_type() else {
            continue;
        };
        if ft.is_symlink() || !ft.is_file() {
            continue;
        }
        let os_name = entry.file_name();
        let Some(disk_name) = os_name.to_str() else {
            continue;
        };
        if attachment_id_from_filename(disk_name).is_some_and(|id| ids.contains(id)) {
            let _ = fs::remove_file(entry.path());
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

/// Removes uploads older than a day that no message or queued message refers to: attachments
/// the user added and then never sent.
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

fn entry_attachment_id(path: &Path) -> &str {
    path.file_name()
        .and_then(|s| s.to_str())
        .and_then(attachment_id_from_filename)
        .or_else(|| path.file_stem().and_then(|s| s.to_str()))
        .unwrap_or("")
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
            if entry
                .file_name()
                .to_str()
                .is_some_and(|name| name.starts_with('.'))
            {
                return false;
            }
            let path = entry.path();
            let id = entry_attachment_id(&path);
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
        let id = entry_attachment_id(&path);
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

/// The prompt handed to the agent CLI: the user's text followed by the attachment file paths.
pub fn prompt_with_attachments(text: &str, attachments: &[MessageAttachment]) -> String {
    let items: Vec<(&MessageAttachment, &str)> = attachments
        .iter()
        .filter_map(|a| a.path.as_deref().map(|p| (a, p)))
        .collect();
    if items.is_empty() {
        return text.to_string();
    }
    let all_images = items.iter().all(|(a, _)| is_image_mime(&a.mime_type));
    let noun = if all_images {
        if items.len() == 1 {
            "image"
        } else {
            "images"
        }
    } else if items.len() == 1 {
        "file"
    } else {
        "files"
    };
    let mut out = String::new();
    let text = text.trim();
    if text.is_empty() {
        out.push_str(&format!("Look at the attached {noun}."));
    } else {
        out.push_str(text);
    }
    let verb = if all_images { "view" } else { "inspect" };
    out.push_str(&format!(
        "\n\nThe user attached {} {noun} to this message. Open each file to {verb} it:\n",
        items.len()
    ));
    for (_, path) in items {
        out.push_str(&format!("- {path}\n"));
    }
    out.trim_end().to_string()
}

/// Short transcript-free label for a message that has attachments, e.g. for the tab preview.
pub fn attachments_label(attachments: &[MessageAttachment]) -> String {
    let count = attachments.len();
    if count == 0 {
        return String::new();
    }
    let image_count = attachments
        .iter()
        .filter(|a| is_image_mime(&a.mime_type))
        .count();
    let (singular, plural) = if image_count == count {
        ("image", "images")
    } else if image_count == 0 {
        ("file", "files")
    } else {
        ("attachment", "attachments")
    };
    if count == 1 {
        format!("[1 {singular}]")
    } else {
        format!("[{count} {plural}]")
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
    fn attachment_id_parses_legacy_and_named_filenames() {
        assert_eq!(
            attachment_id_from_filename("att_0123abcd.png"),
            Some("att_0123abcd")
        );
        assert_eq!(
            attachment_id_from_filename("att_0123abcd_report_2026.pdf"),
            Some("att_0123abcd")
        );
        assert_eq!(
            attachment_id_from_filename("att_0123abcd"),
            Some("att_0123abcd")
        );
        assert_eq!(attachment_id_from_filename("att_.png"), None);
        assert_eq!(attachment_id_from_filename("att_0123xyz.png"), None);
        assert_eq!(attachment_id_from_filename("other_file.txt"), None);
    }

    #[test]
    fn sanitize_filename_strips_paths_traversal_and_unsafe_chars() {
        assert_eq!(
            sanitize_attachment_filename(Some("Q4 Report (Final).pdf")),
            Some("Q4_Report__Final_.pdf".to_string())
        );
        assert_eq!(
            sanitize_attachment_filename(Some("../../etc/passwd")),
            Some("passwd".to_string())
        );
        assert_eq!(
            sanitize_attachment_filename(Some("C:\\Users\\alice\\notes..txt")),
            Some("notes.txt".to_string())
        );
        assert_eq!(
            sanitize_attachment_filename(Some(".hidden.env")),
            Some("hidden.env".to_string())
        );
        assert_eq!(sanitize_attachment_filename(Some("...")), None);
        assert_eq!(sanitize_attachment_filename(Some("   ")), None);
        assert_eq!(sanitize_attachment_filename(None), None);

        let long_name = format!("{}.pdf", "a".repeat(200));
        let sanitized = sanitize_attachment_filename(Some(&long_name)).unwrap();
        assert!(sanitized.len() <= MAX_SANITIZED_FILENAME_LEN);
        assert!(sanitized.ends_with(".pdf"));
    }

    #[test]
    fn prompt_lists_image_and_file_paths_after_the_text() {
        let images = vec![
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
        let prompt = prompt_with_attachments("What is wrong here?", &images);
        assert!(prompt.starts_with("What is wrong here?\n\n"));
        assert!(prompt.contains("attached 2 images"));
        assert!(prompt.ends_with("- /x/att_1.png\n- /x/att_2.jpg"));

        let image_only = prompt_with_attachments("  ", &images[..1]);
        assert!(image_only.starts_with("Look at the attached image."));
        assert!(image_only.ends_with("- /x/att_1.png"));

        let files = vec![MessageAttachment {
            id: "att_3".to_string(),
            name: "report.pdf".to_string(),
            mime_type: "application/pdf".to_string(),
            bytes: 30,
            path: Some("/x/att_3_report.pdf".to_string()),
        }];
        let file_prompt = prompt_with_attachments("", &files);
        assert!(file_prompt.starts_with("Look at the attached file."));
        assert!(file_prompt.contains("attached 1 file"));
        assert!(file_prompt.ends_with("- /x/att_3_report.pdf"));

        assert_eq!(prompt_with_attachments("plain", &[]), "plain");
    }

    #[test]
    fn attachments_label_distinguishes_images_files_and_mixed() {
        let img = MessageAttachment {
            id: "att_1".to_string(),
            name: "a.png".to_string(),
            mime_type: "image/png".to_string(),
            bytes: 10,
            path: None,
        };
        let pdf = MessageAttachment {
            id: "att_2".to_string(),
            name: "doc.pdf".to_string(),
            mime_type: "application/pdf".to_string(),
            bytes: 20,
            path: None,
        };
        assert_eq!(attachments_label(std::slice::from_ref(&img)), "[1 image]");
        assert_eq!(attachments_label(&[img.clone(), img.clone()]), "[2 images]");
        assert_eq!(attachments_label(std::slice::from_ref(&pdf)), "[1 file]");
        assert_eq!(attachments_label(&[pdf.clone(), pdf.clone()]), "[2 files]");
        assert_eq!(attachments_label(&[img, pdf]), "[2 attachments]");
    }

    #[test]
    fn sweep_removes_only_old_unreferenced_uploads() {
        let dir = crate::sys::util::TempDirGuard::new("agentsterm-att-sweep");
        fs::write(dir.join("att_aa.png"), b"kept").unwrap();
        fs::write(dir.join("att_bb_notes.pdf"), b"dropped").unwrap();
        let referenced: HashSet<String> = ["att_aa".to_string()].into_iter().collect();

        sweep_dir_older_than(&dir, &referenced, STALE_UPLOAD_AGE);
        assert!(
            dir.join("att_bb_notes.pdf").exists(),
            "a fresh upload must survive"
        );

        sweep_dir_older_than(&dir, &referenced, Duration::ZERO);
        assert!(dir.join("att_aa.png").exists());
        assert!(!dir.join("att_bb_notes.pdf").exists());
    }

    #[test]
    fn count_unstaged_counts_only_unreferenced_files() {
        let dir = crate::sys::util::TempDirGuard::new("agentsterm-att-count");
        fs::write(dir.join("att_a1b2_report.pdf"), b"kept").unwrap();
        fs::write(dir.join("att_c3d4.png"), b"unstaged1").unwrap();
        fs::write(dir.join("att_e5f6_data.csv"), b"unstaged2").unwrap();
        let referenced: HashSet<String> = ["att_a1b2".to_string()].into_iter().collect();

        assert_eq!(count_unstaged_in_dir(&dir, &referenced), 2);
    }

    #[test]
    fn find_attachment_handles_named_files_spoofed_images_and_rejects_symlinks() {
        let dir = crate::sys::util::TempDirGuard::new("agentsterm-att-sym");
        let att_dir = dir.join("attachments");
        fs::create_dir_all(&att_dir).unwrap();

        let secret = dir.join("secret.txt");
        fs::write(&secret, b"sensitive").unwrap();

        // Regular legacy image attachment is found.
        fs::write(att_dir.join("att_0123abcd.png"), b"\x89PNG\r\n\x1a\nok").unwrap();
        let found = find_attachment_in(&att_dir, "att_0123abcd").unwrap();
        assert_eq!(found.id, "att_0123abcd");
        assert_eq!(found.mime_type, "image/png");
        assert_eq!(found.name, "att_0123abcd.png");

        // Named PDF file is found with clean display name and inferred MIME.
        fs::write(att_dir.join("att_0123abce_budget.pdf"), b"%PDF-1.7\n").unwrap();
        let found_pdf = find_attachment_in(&att_dir, "att_0123abce").unwrap();
        assert_eq!(found_pdf.id, "att_0123abce");
        assert_eq!(found_pdf.name, "budget.pdf");
        assert_eq!(found_pdf.mime_type, "application/pdf");

        // Non-image bytes with a .png filename are NOT reported as image/png.
        fs::write(att_dir.join("att_0123abcf_fake.png"), b"not really a png").unwrap();
        let found_fake = find_attachment_in(&att_dir, "att_0123abcf").unwrap();
        assert_eq!(found_fake.name, "fake.png");
        assert_eq!(found_fake.mime_type, "application/octet-stream");

        // Symlinked attachment file is rejected.
        std::os::unix::fs::symlink(&secret, att_dir.join("att_deadbeef_secret.txt")).unwrap();
        assert!(find_attachment_in(&att_dir, "att_deadbeef").is_none());

        // Symlinked attachments directory itself is rejected.
        let sym_dir = dir.join("attachments_link");
        std::os::unix::fs::symlink(&att_dir, &sym_dir).unwrap();
        assert!(find_attachment_in(&sym_dir, "att_0123abcd").is_none());

        // Symlinks are ignored when counting unstaged uploads.
        let referenced = HashSet::new();
        assert_eq!(count_unstaged_in_dir(&att_dir, &referenced), 3);

        // In-flight hidden .tmp upload files are ignored when counting unstaged uploads.
        fs::write(att_dir.join(".att_upload_deadbeef.tmp"), b"partial").unwrap();
        assert_eq!(count_unstaged_in_dir(&att_dir, &referenced), 3);
    }

    #[test]
    fn streaming_stage_and_open_enforce_bounds_clean_up_temp_files_and_handle_videos() {
        use axum::body::Bytes;
        use futures_util::stream;

        let _env_guard = crate::sys::failpoint::env_lock();
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-att-stream");
        let prev_home = std::env::var_os("AGENTSTERM_HOME");
        std::env::set_var("AGENTSTERM_HOME", &tmp.0);
        struct RestoreHome(Option<std::ffi::OsString>);
        impl Drop for RestoreHome {
            fn drop(&mut self) {
                match &self.0 {
                    Some(v) => std::env::set_var("AGENTSTERM_HOME", v),
                    None => std::env::remove_var("AGENTSTERM_HOME"),
                }
            }
        }
        let _restore = RestoreHome(prev_home);

        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let tab_id = "tab_stream_test";
            let att_dir = tab_attachments_dir(tab_id).unwrap();

            // 1. Multi-chunk PNG split across magic header sniffs correctly and seeks back on open.
            let png_chunks = vec![
                Ok::<Bytes, std::io::Error>(Bytes::from_static(b"\x89PN")),
                Ok(Bytes::from_static(b"G\r\n\x1a\n")),
                Ok(Bytes::from_static(b"payload-bytes")),
            ];
            let staged_png = stage_attachment_stream_with_limit(
                tab_id.to_string(),
                Body::from_stream(stream::iter(png_chunks)),
                Some("photo.png".to_string()),
                Some("application/octet-stream".to_string()),
                HashSet::new(),
                1024,
            )
            .await
            .unwrap();
            assert_eq!(staged_png.mime_type, "image/png");
            assert_eq!(staged_png.bytes, 21);

            let mut opened = open_attachment_async(tab_id.to_string(), staged_png.id.clone())
                .await
                .unwrap();
            assert!(opened.is_image);
            assert_eq!(opened.len, 21);
            let mut read_back = Vec::new();
            opened.file.read_to_end(&mut read_back).unwrap();
            assert_eq!(read_back, b"\x89PNG\r\n\x1a\npayload-bytes");

            // 2. Video without filename falls back to video/mp4 extension from Content-Type.
            let video_bytes = vec![0x42u8; 2048];
            let staged_video = stage_attachment_stream_with_limit(
                tab_id.to_string(),
                Body::from(video_bytes.clone()),
                None,
                Some("video/mp4".to_string()),
                HashSet::new(),
                2048,
            )
            .await
            .unwrap();
            assert_eq!(staged_video.mime_type, "video/mp4");
            assert!(staged_video.name.ends_with(".mp4"));
            assert_eq!(staged_video.bytes, 2048);

            // 3. Exceeding limit mid-stream fails with TooLarge and removes partial temp file.
            let over_chunks = vec![
                Ok::<Bytes, std::io::Error>(Bytes::from(vec![1u8; 600])),
                Ok(Bytes::from(vec![2u8; 600])),
            ];
            let err = stage_attachment_stream_with_limit(
                tab_id.to_string(),
                Body::from_stream(stream::iter(over_chunks)),
                Some("big.mp4".to_string()),
                Some("video/mp4".to_string()),
                HashSet::new(),
                1024,
            )
            .await
            .unwrap_err();
            assert_eq!(err, StageError::TooLarge);

            // 4. Mid-stream IO error removes partial temp file.
            let broken_chunks: Vec<Result<Bytes, std::io::Error>> = vec![
                Ok(Bytes::from_static(b"partial-data")),
                Err(std::io::Error::new(
                    std::io::ErrorKind::ConnectionReset,
                    "reset",
                )),
            ];
            let io_err = stage_attachment_stream_with_limit(
                tab_id.to_string(),
                Body::from_stream(stream::iter(broken_chunks)),
                Some("cut.mp4".to_string()),
                Some("video/mp4".to_string()),
                HashSet::new(),
                1024,
            )
            .await
            .unwrap_err();
            assert!(matches!(io_err, StageError::Io(_)));

            // 5. Empty stream returns Empty and removes temp file.
            let empty_err = stage_attachment_stream_with_limit(
                tab_id.to_string(),
                Body::empty(),
                Some("empty.mp4".to_string()),
                Some("video/mp4".to_string()),
                HashSet::new(),
                1024,
            )
            .await
            .unwrap_err();
            assert_eq!(empty_err, StageError::Empty);

            // Verify zero leftover temp files in attachments dir (only the 2 successful uploads).
            let entries: Vec<String> = fs::read_dir(&att_dir)
                .unwrap()
                .flatten()
                .map(|e| e.file_name().to_string_lossy().into_owned())
                .collect();
            assert_eq!(entries.len(), 2, "unexpected leftover files: {entries:?}");
            assert!(
                entries.iter().all(|name| !name.starts_with('.')),
                "temp files leaked: {entries:?}"
            );
        });
    }
}
