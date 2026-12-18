//! Safe read-only serving of VM-local image files referenced inline in agent chat messages.
//!
//! Unlike uploaded user attachments (which live in a private per-tab staging folder and are
//! immutable), inline images may point to any readable raster image on the VM (absolute path,
//! `~/...`, or relative to the tab's `cwd`) and may be overwritten across turns. We therefore:
//! - Reject non-regular files (directories, FIFOs, sockets, device nodes) after opening with
//!   `O_NONBLOCK` so opening a FIFO can never block the daemon.
//! - Cap reads to [`MAX_INLINE_IMAGE_BYTES`].
//! - Sniff magic bytes via [`sniff_image`] so non-image files are rejected with `415` without
//!   leaking bytes.
//! - Return a strong `ETag` based on inode, length, and mtime so unchanged images reuse cache
//!   via `If-None-Match` → `304 Not Modified` while overwritten images refresh immediately.

use std::fs::OpenOptions;
use std::io::{ErrorKind, Read};
#[cfg(unix)]
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf};
use std::time::UNIX_EPOCH;

use crate::content::attachments::{sniff_image, MAX_ATTACHMENT_BYTES};
use crate::sys::config::home_dir;

pub const MAX_INLINE_IMAGE_BYTES: usize = MAX_ATTACHMENT_BYTES;
const MAX_INLINE_IMAGE_PATH_LEN: usize = 4096;
const SNIFF_HEADER_LEN: usize = 32;

#[derive(Debug, PartialEq, Eq)]
pub enum InlineImageOutcome {
    Image {
        bytes: Vec<u8>,
        mime_type: String,
        etag: String,
    },
    NotModified {
        mime_type: String,
        etag: String,
    },
}

#[derive(Debug, PartialEq, Eq, thiserror::Error)]
pub enum InlineImageError {
    #[error("Invalid image path")]
    InvalidPath,
    #[error("Image not found")]
    NotFound,
    #[error("Permission denied")]
    PermissionDenied,
    #[error("Image exceeds maximum allowed size")]
    TooLarge,
    #[error("File is not a supported image")]
    UnsupportedMediaType,
    #[error("{0}")]
    Io(String),
}

fn expand_tilde(raw: &str) -> PathBuf {
    if raw == "~" {
        home_dir()
    } else if let Some(rest) = raw.strip_prefix("~/") {
        home_dir().join(rest)
    } else {
        PathBuf::from(raw)
    }
}

fn normalize_path(path: &Path) -> PathBuf {
    let mut normalized = PathBuf::new();
    for comp in path.components() {
        match comp {
            Component::CurDir => {}
            Component::ParentDir => {
                normalized.pop();
            }
            other => normalized.push(other),
        }
    }
    if normalized.as_os_str().is_empty() {
        PathBuf::from("/")
    } else {
        normalized
    }
}

/// Resolves an inline image path against `tab_cwd` and rejects malformed/control-character paths.
pub fn resolve_inline_image_path(
    tab_cwd: &str,
    raw_path: &str,
) -> Result<PathBuf, InlineImageError> {
    let trimmed = raw_path.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_INLINE_IMAGE_PATH_LEN {
        return Err(InlineImageError::InvalidPath);
    }
    if trimmed.bytes().any(|b| b < 0x20 || b == 0x7f) {
        return Err(InlineImageError::InvalidPath);
    }
    let expanded = expand_tilde(trimmed);
    let joined = if expanded.is_absolute() {
        expanded
    } else {
        let base = expand_tilde(tab_cwd.trim());
        let abs_base = if base.is_absolute() {
            base
        } else {
            home_dir().join(base)
        };
        abs_base.join(expanded)
    };
    Ok(normalize_path(&joined))
}

fn compute_etag(meta: &std::fs::Metadata) -> String {
    let (mtime_secs, mtime_nanos) = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| (d.as_secs(), d.subsec_nanos()))
        .unwrap_or((0, 0));
    #[cfg(unix)]
    let ino = meta.ino();
    #[cfg(not(unix))]
    let ino = 0u64;
    format!(
        "\"{:x}-{:x}-{:x}-{:x}\"",
        ino,
        meta.len(),
        mtime_secs,
        mtime_nanos
    )
}

fn etag_matches(if_none_match: &str, current_etag: &str) -> bool {
    let current = current_etag.trim();
    if if_none_match.trim() == "*" {
        return true;
    }
    if_none_match.split(',').any(|candidate| {
        let token = candidate.trim();
        let stripped = token.strip_prefix("W/").unwrap_or(token).trim();
        stripped == current
    })
}

fn map_open_error(err: &std::io::Error) -> InlineImageError {
    match err.kind() {
        ErrorKind::NotFound => InlineImageError::NotFound,
        ErrorKind::PermissionDenied => InlineImageError::PermissionDenied,
        ErrorKind::InvalidInput => InlineImageError::InvalidPath,
        _ => InlineImageError::Io(err.to_string()),
    }
}

fn read_prefix(file: &mut std::fs::File, max_len: usize) -> Result<Vec<u8>, InlineImageError> {
    let mut header = Vec::with_capacity(max_len);
    let mut buf = [0u8; SNIFF_HEADER_LEN];
    while header.len() < max_len {
        let want = (max_len - header.len()).min(buf.len());
        match file.read(&mut buf[..want]) {
            Ok(0) => break,
            Ok(n) => header.extend_from_slice(&buf[..n]),
            Err(err) if err.kind() == ErrorKind::Interrupted => continue,
            Err(err) => return Err(InlineImageError::Io(err.to_string())),
        }
    }
    Ok(header)
}

pub fn read_inline_image(
    tab_cwd: &str,
    raw_path: &str,
    if_none_match: Option<&str>,
) -> Result<InlineImageOutcome, InlineImageError> {
    let resolved = resolve_inline_image_path(tab_cwd, raw_path)?;
    let mut opts = OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    opts.custom_flags(libc::O_NONBLOCK);

    let mut file = opts.open(&resolved).map_err(|err| map_open_error(&err))?;
    let meta = file
        .metadata()
        .map_err(|err| InlineImageError::Io(err.to_string()))?;
    if !meta.file_type().is_file() {
        return Err(InlineImageError::UnsupportedMediaType);
    }
    let file_len = meta.len();
    if file_len == 0 {
        return Err(InlineImageError::UnsupportedMediaType);
    }
    if file_len > MAX_INLINE_IMAGE_BYTES as u64 {
        return Err(InlineImageError::TooLarge);
    }

    let header = read_prefix(&mut file, SNIFF_HEADER_LEN)?;
    let Some((_, mime_type)) = sniff_image(&header) else {
        return Err(InlineImageError::UnsupportedMediaType);
    };
    let etag = compute_etag(&meta);
    if let Some(inm) = if_none_match {
        if etag_matches(inm, &etag) {
            return Ok(InlineImageOutcome::NotModified {
                mime_type: mime_type.to_string(),
                etag,
            });
        }
    }

    let remaining_cap = (MAX_INLINE_IMAGE_BYTES - header.len() + 1) as u64;
    let mut bytes = Vec::with_capacity((file_len as usize).min(MAX_INLINE_IMAGE_BYTES));
    bytes.extend_from_slice(&header);
    file.take(remaining_cap)
        .read_to_end(&mut bytes)
        .map_err(|err| InlineImageError::Io(err.to_string()))?;
    if bytes.len() > MAX_INLINE_IMAGE_BYTES {
        return Err(InlineImageError::TooLarge);
    }

    Ok(InlineImageOutcome::Image {
        bytes,
        mime_type: mime_type.to_string(),
        etag,
    })
}

pub async fn read_inline_image_async(
    tab_cwd: String,
    raw_path: String,
    if_none_match: Option<String>,
) -> Result<InlineImageOutcome, InlineImageError> {
    tokio::task::spawn_blocking(move || {
        read_inline_image(&tab_cwd, &raw_path, if_none_match.as_deref())
    })
    .await
    .map_err(|err| InlineImageError::Io(err.to_string()))?
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sys::util::TempDirGuard;
    use std::fs;

    const MINIMAL_PNG: &[u8] = &[
        0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, b'I', b'H', b'D',
        b'R', 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00, 0x90,
        0x77, 0x53, 0xde,
    ];
    const MINIMAL_JPEG: &[u8] = &[0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, b'J', b'F', b'I', b'F'];

    #[test]
    fn resolves_relative_absolute_and_rejects_control_chars() {
        let tmp = TempDirGuard::new("agentsterm-inline-resolve");
        let cwd = tmp.as_path().to_string_lossy().to_string();
        assert_eq!(
            resolve_inline_image_path(&cwd, "shots/a.png").unwrap(),
            tmp.as_path().join("shots/a.png")
        );
        assert_eq!(
            resolve_inline_image_path(&cwd, "./shots/../b.jpg").unwrap(),
            tmp.as_path().join("b.jpg")
        );
        assert_eq!(
            resolve_inline_image_path(&cwd, "/tmp/demo.webp").unwrap(),
            PathBuf::from("/tmp/demo.webp")
        );
        assert_eq!(
            resolve_inline_image_path(&cwd, "").unwrap_err(),
            InlineImageError::InvalidPath
        );
        assert_eq!(
            resolve_inline_image_path(&cwd, "bad\0path.png").unwrap_err(),
            InlineImageError::InvalidPath
        );
        assert_eq!(
            resolve_inline_image_path(&cwd, "bad\npath.png").unwrap_err(),
            InlineImageError::InvalidPath
        );
    }

    #[test]
    fn reads_valid_images_supports_etag_304_and_rejects_non_images() {
        let tmp = TempDirGuard::new("agentsterm-inline-read");
        let cwd = tmp.as_path().to_string_lossy().to_string();
        let png_path = tmp.as_path().join("preview.png");
        fs::write(&png_path, MINIMAL_PNG).unwrap();
        let jpg_path = tmp.as_path().join("sub").join("photo.jpg");
        fs::create_dir_all(jpg_path.parent().unwrap()).unwrap();
        fs::write(&jpg_path, MINIMAL_JPEG).unwrap();
        let txt_path = tmp.as_path().join("fake.png");
        fs::write(&txt_path, b"not actually a png").unwrap();

        let first = read_inline_image(&cwd, png_path.to_str().unwrap(), None).unwrap();
        let etag = match first {
            InlineImageOutcome::Image {
                bytes,
                mime_type,
                etag,
            } => {
                assert_eq!(bytes, MINIMAL_PNG);
                assert_eq!(mime_type, "image/png");
                etag
            }
            InlineImageOutcome::NotModified { .. } => panic!("expected full image"),
        };

        let cached = read_inline_image(&cwd, png_path.to_str().unwrap(), Some(&etag)).unwrap();
        assert_eq!(
            cached,
            InlineImageOutcome::NotModified {
                mime_type: "image/png".to_string(),
                etag: etag.clone(),
            }
        );

        // Relative path resolved against tab cwd.
        let rel = read_inline_image(&cwd, "sub/photo.jpg", None).unwrap();
        assert!(matches!(
            rel,
            InlineImageOutcome::Image { ref mime_type, .. } if mime_type == "image/jpeg"
        ));

        // Non-image content with .png extension must be rejected via magic-byte sniffing.
        assert_eq!(
            read_inline_image(&cwd, "fake.png", None).unwrap_err(),
            InlineImageError::UnsupportedMediaType
        );
        assert_eq!(
            read_inline_image(&cwd, "missing.png", None).unwrap_err(),
            InlineImageError::NotFound
        );
        // Directory is rejected without erroring as IO.
        assert_eq!(
            read_inline_image(&cwd, "sub", None).unwrap_err(),
            InlineImageError::UnsupportedMediaType
        );
    }

    #[cfg(unix)]
    #[test]
    fn rejects_fifo_without_blocking() {
        let tmp = TempDirGuard::new("agentsterm-inline-fifo");
        let fifo_path = tmp.as_path().join("pipe.png");
        let c_path = std::ffi::CString::new(fifo_path.to_string_lossy().as_bytes()).unwrap();
        // SAFETY: valid NUL-terminated path passed to mkfifo.
        let rc = unsafe { libc::mkfifo(c_path.as_ptr(), 0o600) };
        assert_eq!(rc, 0, "mkfifo failed");

        let cwd = tmp.as_path().to_string_lossy().to_string();
        assert_eq!(
            read_inline_image(&cwd, "pipe.png", None).unwrap_err(),
            InlineImageError::UnsupportedMediaType
        );
    }
}
