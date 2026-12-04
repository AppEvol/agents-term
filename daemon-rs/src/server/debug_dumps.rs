use base64::Engine;
use chrono::{TimeZone, Utc};
use regex::Regex;
use serde_json::{json, Value};
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use crate::protocol::{
    DebugDumpSummary, DebugDumpUploadRequest, DebugDumpUploadResponse, DebugDumpsListResponse,
    FsDirectoryEntry, FsListResponse,
};
use crate::store::resolve_abs_path;
use crate::sys::config::{
    debug_dumps_root, ensure_config_dir, ensure_dir_0700, home_dir, next_atomic_seq,
};
use crate::sys::util::{now_ms, rand_hex};

/// Maximum number of debug dump directories kept on disk; oldest directories are pruned on upload.
const MAX_DEBUG_DUMPS: usize = 25;

fn dump_segment_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"[^A-Za-z0-9._-]+").unwrap())
}

pub(crate) fn sanitize_dump_segment(raw: Option<&str>) -> String {
    let s = raw.unwrap_or("").trim();
    let cleaned = dump_segment_re().replace_all(s, "_");
    let trimmed = cleaned.trim_matches(['_', '.']);
    let truncated: String = trimmed.chars().take(64).collect();
    if truncated.is_empty() || truncated.contains("..") {
        rand_hex(4)
    } else {
        truncated
    }
}

fn utc_stamp(epoch_ms: i64) -> String {
    Utc.timestamp_millis_opt(epoch_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .format("%Y%m%d-%H%M%SZ")
        .to_string()
}

fn iso_ms(epoch_ms: i64) -> String {
    Utc.timestamp_millis_opt(epoch_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .format("%Y-%m-%dT%H:%M:%S%.3fZ")
        .to_string()
}

fn nonblank(v: Option<&str>) -> bool {
    v.map(|s| !s.trim().is_empty()).unwrap_or(false)
}

fn failed_debug_dump_response(safe_id: String) -> DebugDumpUploadResponse {
    DebugDumpUploadResponse {
        ok: false,
        dump_id: safe_id,
        remote_dir: String::new(),
        latest_symlink: None,
        files: Vec::new(),
    }
}

pub fn save_debug_dump(payload: &DebugDumpUploadRequest) -> DebugDumpUploadResponse {
    if ensure_config_dir().is_err() {
        return failed_debug_dump_response(sanitize_dump_segment(payload.dump_id.as_deref()));
    }
    save_debug_dump_in(&debug_dumps_root(), payload)
}

pub(crate) fn save_debug_dump_in(
    root: &Path,
    payload: &DebugDumpUploadRequest,
) -> DebugDumpUploadResponse {
    use std::os::unix::fs::DirBuilderExt;

    let safe_id = sanitize_dump_segment(payload.dump_id.as_deref());
    if ensure_dir_0700(root).is_err() {
        return failed_debug_dump_response(safe_id);
    }

    let created_at = payload.created_at.unwrap_or_else(now_ms);
    let stamp = utc_stamp(created_at);
    let mut dir_builder = fs::DirBuilder::new();
    dir_builder.mode(0o700);
    let mut created_dir: Option<(String, PathBuf)> = None;
    for _ in 0..8 {
        let candidate_name = format!("{stamp}_{safe_id}_{}", rand_hex(4));
        let candidate_path = root.join(&candidate_name);
        match dir_builder.create(&candidate_path) {
            Ok(()) => {
                created_dir = Some((candidate_name, candidate_path));
                break;
            }
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return failed_debug_dump_response(safe_id),
        }
    }
    let Some((dir_name, remote_dir)) = created_dir else {
        return failed_debug_dump_response(safe_id);
    };

    let mut files: Vec<String> = Vec::new();
    let write_file = |files: &mut Vec<String>, name: &str, bytes: &[u8]| {
        if let Ok(mut f) = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(remote_dir.join(name))
        {
            if f.write_all(bytes).is_ok() {
                files.push(name.to_string());
            }
        }
    };

    let events_ndjson = payload.events_ndjson.as_deref().unwrap_or("");
    let event_count = events_ndjson
        .lines()
        .filter(|l| !l.trim().is_empty())
        .count();
    let has_logcat = nonblank(payload.logcat.as_deref());
    let has_last_crash = nonblank(payload.last_crash.as_deref());
    let has_screenshot = nonblank(payload.screenshot_png_base64.as_deref());
    let created_at_iso = iso_ms(created_at);
    let app_version = payload
        .app_version
        .as_deref()
        .filter(|s| !s.is_empty())
        .unwrap_or("unknown");
    let device_info = payload
        .device_info
        .as_deref()
        .filter(|s| !s.is_empty())
        .unwrap_or("unknown");
    let connection_summary = payload.connection_summary.as_deref().unwrap_or("");

    let meta = json!({
        "dumpId": safe_id,
        "dirName": dir_name,
        "createdAt": created_at,
        "createdAtIso": created_at_iso,
        "note": payload.note,
        "appVersion": app_version,
        "deviceInfo": device_info,
        "connectionSummary": connection_summary,
        "eventCount": event_count,
        "hasLogcat": has_logcat,
        "hasLastCrash": has_last_crash,
        "hasScreenshot": has_screenshot,
    });
    write_file(
        &mut files,
        "meta.json",
        format!(
            "{}\n",
            serde_json::to_string_pretty(&meta).unwrap_or_default()
        )
        .as_bytes(),
    );

    if let Some(state_json) = payload
        .workspace_state_json
        .as_deref()
        .filter(|s| !s.trim().is_empty())
    {
        let formatted = match serde_json::from_str::<Value>(state_json) {
            Ok(parsed) => format!(
                "{}\n",
                serde_json::to_string_pretty(&parsed).unwrap_or_default()
            ),
            Err(_) => state_json.to_string(),
        };
        write_file(&mut files, "state.json", formatted.as_bytes());
    }

    write_file(
        &mut files,
        "events.ndjson",
        format!("{}\n", events_ndjson.trim_end()).as_bytes(),
    );
    if let Some(logcat) = payload.logcat.as_deref().filter(|s| !s.trim().is_empty()) {
        write_file(&mut files, "logcat.txt", logcat.as_bytes());
    }
    if let Some(crash) = payload
        .last_crash
        .as_deref()
        .filter(|s| !s.trim().is_empty())
    {
        write_file(&mut files, "crash.txt", crash.as_bytes());
    }
    if let Some(b64) = payload
        .screenshot_png_base64
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if let Ok(png) = base64::engine::general_purpose::STANDARD.decode(b64) {
            if !png.is_empty() {
                write_file(&mut files, "screenshot.png", &png);
            }
        }
    }

    let yes_no = |flag: bool, file: &str| {
        if flag {
            format!("yes (`{file}`)")
        } else {
            "no".to_string()
        }
    };
    let mut summary = vec![
        format!("# AgentsTerm Android Debug Dump ({safe_id})"),
        String::new(),
        format!("- **Captured (UTC):** {created_at_iso}"),
        format!("- **App Version:** {app_version}"),
        format!("- **Device:** {device_info}"),
        format!(
            "- **Connection:** {}",
            if connection_summary.is_empty() {
                "n/a"
            } else {
                connection_summary
            }
        ),
        format!("- **Buffered Events:** {event_count}"),
        format!(
            "- **Crash Trace Included:** {}",
            yes_no(has_last_crash, "crash.txt")
        ),
        format!(
            "- **Screenshot Included:** {}",
            yes_no(has_screenshot, "screenshot.png")
        ),
        format!(
            "- **Logcat Included:** {}",
            yes_no(has_logcat, "logcat.txt")
        ),
        String::new(),
    ];
    if let Some(note) = payload
        .note
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        summary.push("## User Note".to_string());
        summary.push(String::new());
        summary.push(note.to_string());
        summary.push(String::new());
    }
    summary.push("## Files in This Dump".to_string());
    for f in &files {
        summary.push(format!("- `{f}`"));
    }
    summary.push("- `summary.md`".to_string());
    summary.push(String::new());
    write_file(&mut files, "summary.md", summary.join("\n").as_bytes());

    let latest = root.join("latest");
    let latest_can_replace = match fs::symlink_metadata(&latest) {
        Ok(meta) => meta.file_type().is_symlink(),
        Err(err) => err.kind() == std::io::ErrorKind::NotFound,
    };
    let latest_symlink = if latest_can_replace {
        let tmp_link = root.join(format!(
            ".latest.tmp.{}.{}",
            std::process::id(),
            next_atomic_seq()
        ));
        let _ = fs::remove_file(&tmp_link);
        if std::os::unix::fs::symlink(&dir_name, &tmp_link).is_ok() {
            if fs::rename(&tmp_link, &latest).is_ok() {
                Some(latest.to_string_lossy().into_owned())
            } else {
                let _ = fs::remove_file(&tmp_link);
                None
            }
        } else {
            None
        }
    } else {
        None
    };

    prune_old_debug_dumps(root, MAX_DEBUG_DUMPS, Some(&dir_name));

    DebugDumpUploadResponse {
        ok: true,
        dump_id: safe_id,
        remote_dir: remote_dir.to_string_lossy().into_owned(),
        latest_symlink,
        files,
    }
}

/// Removes the oldest debug dump directories beyond `keep`, always preserving `preserve_dir`.
pub(super) fn prune_old_debug_dumps(root: &Path, keep: usize, preserve_dir: Option<&str>) {
    let Ok(entries) = fs::read_dir(root) else {
        return;
    };
    let mut dirs: Vec<(String, std::path::PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if name == "latest" || name.starts_with('.') {
            continue;
        }
        let path = entry.path();
        if path.is_symlink() || !path.is_dir() {
            continue;
        }
        dirs.push((name, path));
    }
    if dirs.len() <= keep {
        return;
    }
    // Directory names begin with `YYYYMMDD-HHMMSSZ_`, so descending name order puts newest first.
    dirs.sort_by(|a, b| b.0.cmp(&a.0));
    let has_preserved = preserve_dir.is_some_and(|p| dirs.iter().any(|(n, _)| n == p));
    let other_limit = if has_preserved {
        keep.saturating_sub(1)
    } else {
        keep
    };
    let mut kept_others = 0usize;
    let mut to_remove = Vec::new();
    for (name, path) in dirs {
        if preserve_dir == Some(name.as_str()) {
            continue;
        }
        if kept_others < other_limit {
            kept_others += 1;
        } else {
            to_remove.push(path);
        }
    }
    for path in to_remove {
        let _ = fs::remove_dir_all(path);
    }
}

pub fn list_debug_dumps() -> DebugDumpsListResponse {
    let root = debug_dumps_root();
    if !root.exists() {
        return DebugDumpsListResponse {
            root: root.to_string_lossy().into_owned(),
            dumps: Vec::new(),
        };
    }
    let mut dumps: Vec<DebugDumpSummary> = Vec::new();
    if let Ok(entries) = fs::read_dir(&root) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if name == "latest" {
                continue;
            }
            let Ok(ft) = entry.file_type() else { continue };
            if !ft.is_dir() || ft.is_symlink() {
                continue;
            }
            let mut files: Vec<String> = fs::read_dir(entry.path())
                .ok()
                .map(|it| {
                    it.flatten()
                        .map(|p| p.file_name().to_string_lossy().to_string())
                        .collect()
                })
                .unwrap_or_default();
            files.sort();
            dumps.push(DebugDumpSummary {
                dir_name: name,
                remote_dir: entry.path().to_string_lossy().into_owned(),
                files,
            });
        }
    }
    dumps.sort_by(|a, b| b.dir_name.cmp(&a.dir_name));
    dumps.truncate(25);
    DebugDumpsListResponse {
        root: root.to_string_lossy().into_owned(),
        dumps,
    }
}

pub fn list_directories(requested: Option<&str>) -> FsListResponse {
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
