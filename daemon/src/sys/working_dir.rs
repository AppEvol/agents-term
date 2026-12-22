//! Working-directory path handling: `~` expansion, normalization to an absolute path, and the
//! checks that a tab's working directory exists.

use std::fs;

use crate::sys::config::home_dir;

pub fn resolve_abs_path(raw: &str) -> String {
    let trimmed = raw.trim();
    let expanded = if trimmed == "~" {
        home_dir()
    } else if let Some(rest) = trimmed.strip_prefix("~/") {
        home_dir().join(rest)
    } else {
        std::path::PathBuf::from(trimmed)
    };
    let joined = if expanded.is_absolute() {
        expanded
    } else {
        std::env::current_dir()
            .unwrap_or_else(|_| home_dir())
            .join(expanded)
    };
    let mut normalized = std::path::PathBuf::new();
    for comp in joined.components() {
        match comp {
            std::path::Component::CurDir => {}
            std::path::Component::ParentDir => {
                normalized.pop();
            }
            other => normalized.push(other),
        }
    }
    if normalized.as_os_str().is_empty() {
        "/".to_string()
    } else {
        normalized.to_string_lossy().to_string()
    }
}

pub fn validate_working_dir(raw: &str) -> Result<String, String> {
    let resolved = resolve_abs_path(raw);
    match fs::metadata(&resolved) {
        Ok(meta) if meta.is_dir() => Ok(resolved),
        Ok(_) => Err(format!("Working directory is not a directory: {resolved}")),
        Err(_) => Err(format!("Working directory does not exist: {resolved}")),
    }
}

pub async fn validate_working_dir_async(raw: String) -> Result<String, String> {
    tokio::task::spawn_blocking(move || validate_working_dir(&raw))
        .await
        .map_err(|e| format!("Failed to validate working directory: {e}"))?
}
