use std::fs;
use std::path::Path;

use crate::protocol::{FsDirectoryEntry, FsListResponse};
use crate::store::resolve_abs_path;
use crate::sys::config::home_dir;

fn list_directories(requested: Option<&str>) -> FsListResponse {
    let target = match requested.map(str::trim).filter(|s| !s.is_empty()) {
        Some(r) => resolve_abs_path(r),
        None => home_dir().to_string_lossy().to_string(),
    };
    let target_path = Path::new(&target);
    let parent = target_path
        .parent()
        .filter(|p| *p != target_path)
        .map(|p| p.to_string_lossy().to_string());
    let mut directories: Vec<FsDirectoryEntry> = Vec::new();
    if let Ok(entries) = fs::read_dir(target_path) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if name.starts_with('.') {
                continue;
            }
            let p = entry.path();
            if fs::metadata(&p).map(|m| m.is_dir()).unwrap_or(false) {
                directories.push(FsDirectoryEntry {
                    name,
                    path: p.to_string_lossy().into_owned(),
                });
            }
        }
    }
    directories.sort_by(|a, b| {
        a.name
            .to_lowercase()
            .cmp(&b.name.to_lowercase())
            .then_with(|| a.name.cmp(&b.name))
    });
    let exists = target_path.is_dir();
    FsListResponse {
        path: target,
        parent,
        directories,
        exists,
    }
}

pub(super) async fn list_directories_async(requested: Option<String>) -> FsListResponse {
    tokio::task::spawn_blocking(move || list_directories(requested.as_deref()))
        .await
        .unwrap_or_else(|_| FsListResponse {
            path: "/".to_string(),
            parent: None,
            directories: Vec::new(),
            exists: false,
        })
}
