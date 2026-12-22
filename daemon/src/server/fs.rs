//! Directory listing behind the app's folder picker (`GET /api/fs`).

use std::fs;
use std::path::Path;

use crate::protocol::{FsDirectoryEntry, FsListResponse};
use crate::sys::config::home_dir;
use crate::sys::working_dir::resolve_abs_path;

/// Default cap on subdirectories returned by `GET /api/fs` so large directories like `/tmp`
/// never transfer thousands of entries in a single response.
pub(crate) const DEFAULT_FS_LIST_LIMIT: usize = 50;

/// Hard upper bound on `limit` query parameter for `GET /api/fs`.
pub(crate) const MAX_FS_LIST_LIMIT: usize = 200;

fn list_directories(
    requested: Option<&str>,
    query: Option<&str>,
    limit: Option<usize>,
) -> FsListResponse {
    let target = match requested.map(str::trim).filter(|s| !s.is_empty()) {
        Some(r) => resolve_abs_path(r),
        None => home_dir().to_string_lossy().to_string(),
    };
    let filter_lower = query
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_lowercase);
    let effective_limit = limit
        .unwrap_or(DEFAULT_FS_LIST_LIMIT)
        .clamp(1, MAX_FS_LIST_LIMIT);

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
            if let Some(ref q) = filter_lower {
                if !name.to_lowercase().contains(q) {
                    continue;
                }
            }
            let p = entry.path();
            let is_dir = match entry.file_type() {
                Ok(ft) if ft.is_dir() => true,
                Ok(ft) if ft.is_symlink() => fs::metadata(&p).map(|m| m.is_dir()).unwrap_or(false),
                Ok(_) => false,
                Err(_) => fs::metadata(&p).map(|m| m.is_dir()).unwrap_or(false),
            };
            if is_dir {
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
    let total_count = directories.len();
    let truncated = total_count > effective_limit;
    if truncated {
        directories.truncate(effective_limit);
    }
    let exists = target_path.is_dir();
    FsListResponse {
        path: target,
        parent,
        directories,
        exists,
        truncated,
        total_count,
    }
}

pub(super) async fn list_directories_async(
    requested: Option<String>,
    query: Option<String>,
    limit: Option<usize>,
) -> FsListResponse {
    tokio::task::spawn_blocking(move || {
        list_directories(requested.as_deref(), query.as_deref(), limit)
    })
    .await
    .unwrap_or_else(|_| FsListResponse {
        path: "/".to_string(),
        parent: None,
        directories: Vec::new(),
        exists: false,
        truncated: false,
        total_count: 0,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    use crate::sys::util::TempDirGuard;

    #[test]
    fn list_directories_caps_default_limit_and_reports_truncation() {
        let tmp = TempDirGuard::new("agentsterm-fs-cap");
        let total_dirs = DEFAULT_FS_LIST_LIMIT + 15;
        for i in 0..total_dirs {
            fs::create_dir(tmp.as_path().join(format!("dir-{i:03}"))).expect("create dir");
        }
        // Hidden dirs and regular files are ignored.
        fs::create_dir(tmp.as_path().join(".hidden")).expect("create hidden dir");
        fs::write(tmp.as_path().join("plain-file.txt"), b"hello").expect("create file");

        let res = list_directories(tmp.as_path().to_str(), None, None);
        assert!(res.exists);
        assert!(res.truncated);
        assert_eq!(res.total_count, total_dirs);
        assert_eq!(res.directories.len(), DEFAULT_FS_LIST_LIMIT);
        assert_eq!(res.directories[0].name, "dir-000");
        assert_eq!(
            res.directories[DEFAULT_FS_LIST_LIMIT - 1].name,
            format!("dir-{:03}", DEFAULT_FS_LIST_LIMIT - 1)
        );
    }

    #[test]
    fn list_directories_filters_case_insensitively_and_respects_limit_bounds() {
        let tmp = TempDirGuard::new("agentsterm-fs-filter");
        for name in [
            "Alpha",
            "beta-project",
            "GAMMA-project",
            "delta",
            "my-Project-2",
        ] {
            fs::create_dir(tmp.as_path().join(name)).expect("create dir");
        }

        let filtered = list_directories(tmp.as_path().to_str(), Some("  PROJECT "), None);
        assert!(filtered.exists);
        assert!(!filtered.truncated);
        assert_eq!(filtered.total_count, 3);
        let names: Vec<&str> = filtered
            .directories
            .iter()
            .map(|d| d.name.as_str())
            .collect();
        assert_eq!(names, vec!["beta-project", "GAMMA-project", "my-Project-2"]);

        let capped = list_directories(tmp.as_path().to_str(), Some("project"), Some(2));
        assert!(capped.truncated);
        assert_eq!(capped.total_count, 3);
        let capped_names: Vec<&str> = capped.directories.iter().map(|d| d.name.as_str()).collect();
        assert_eq!(capped_names, vec!["beta-project", "GAMMA-project"]);

        // Zero clamps to 1.
        let min_clamped = list_directories(tmp.as_path().to_str(), None, Some(0));
        assert!(min_clamped.truncated);
        assert_eq!(min_clamped.directories.len(), 1);
        assert_eq!(min_clamped.total_count, 5);
    }

    #[test]
    fn list_directories_clamps_excessive_limit_to_max() {
        let tmp = TempDirGuard::new("agentsterm-fs-max");
        let total = MAX_FS_LIST_LIMIT + 10;
        for i in 0..total {
            fs::create_dir(tmp.as_path().join(format!("item-{i:04}"))).expect("create dir");
        }
        let res = list_directories(tmp.as_path().to_str(), None, Some(10_000));
        assert!(res.truncated);
        assert_eq!(res.total_count, total);
        assert_eq!(res.directories.len(), MAX_FS_LIST_LIMIT);
    }

    #[cfg(unix)]
    #[test]
    fn list_directories_includes_symlinks_to_directories_only() {
        use std::os::unix::fs::symlink;

        let tmp = TempDirGuard::new("agentsterm-fs-symlink");
        let target_dir = tmp.as_path().join("real-dir");
        let target_file = tmp.as_path().join("real-file");
        fs::create_dir(&target_dir).expect("dir");
        fs::write(&target_file, b"x").expect("file");
        symlink(&target_dir, tmp.as_path().join("link-to-dir")).expect("symlink dir");
        symlink(&target_file, tmp.as_path().join("link-to-file")).expect("symlink file");

        let res = list_directories(tmp.as_path().to_str(), None, None);
        let names: Vec<&str> = res.directories.iter().map(|d| d.name.as_str()).collect();
        assert_eq!(names, vec!["link-to-dir", "real-dir"]);
        assert!(!res.truncated);
        assert_eq!(res.total_count, 2);
    }
}
