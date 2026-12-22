//! Update steps on disk: download, stage, back up, swap and restore the daemon binary, pending
//! update records, and starting the rollback watchdog.

use serde_json::Value;
use std::collections::HashSet;
use std::env;
use std::fs::{self, File, OpenOptions};
use std::io::Read;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

use crate::protocol::{DaemonSelfUpdateInfo, DaemonUpdatePhase};
use crate::sys::config::{
    agents_term_home, bin_dir, daemon_commit, daemon_lock_path, daemon_log_path, daemon_pid_path,
    ensure_config_dir, installed_daemon_path, is_daemon_lock_held, next_atomic_seq,
    prev_daemon_path, resolve_system_binary, staged_daemon_path, sweep_stale_tmp_files, sync_dir,
    tmp_dir, update_last_error_path, update_pending_path, update_prev_meta_path, write_atomic_file,
    BUILD_HASH, SERVER_VERSION,
};
use crate::sys::failpoint;
use crate::sys::install::{
    ensure_app_cli_symlinks, env_is_one, is_daemon_process_for_home, kill_pid_gracefully,
};
use crate::sys::log::{log_error, log_info, log_warn};
use crate::sys::util::now_ms;

use super::verify::{
    compute_file_sha256, extract_embedded_build_hash, parse_sha256_file_for_asset,
    read_installed_binary_hash, resolve_release_urls, resolve_release_verifying_key,
    validate_build_hash, validate_version_tag, verify_sha256_signature, TEST_SIGNING_PUBKEY_ENV,
};
use super::{
    LastUpdateError, PendingUpdate, PrevMeta, RestartPlan, StagedBinary, COMMAND_CAPTURE_MAX_BYTES,
    DEFAULT_ROLLBACK_WATCH_TIMEOUT_SECS, DOWNLOAD_MAX_TIMEOUT, VERIFY_BINARY_TIMEOUT,
    WGET_IO_TIMEOUT_SECS,
};
use crate::sys::util::TempDirGuard;

pub fn is_self_update_supported() -> bool {
    !env_is_one("AGENTSTERM_DISABLE_SELF_UPDATE")
}

pub fn current_running_hash() -> String {
    daemon_commit()
}

pub(super) fn info_matches_hash(info: &Value, target_hash: &str) -> bool {
    let commit = info.get("commit").and_then(Value::as_str).unwrap_or("");
    if !commit.is_empty() {
        return commit.eq_ignore_ascii_case(target_hash);
    }
    let build_hash = info.get("buildHash").and_then(Value::as_str).unwrap_or("");
    !build_hash.is_empty() && build_hash.eq_ignore_ascii_case(target_hash)
}

pub(super) fn is_executable_file(path: &Path) -> bool {
    fs::metadata(path)
        .map(|m| m.is_file() && (m.permissions().mode() & 0o111 != 0))
        .unwrap_or(false)
}

pub(super) fn read_prev_meta() -> Option<PrevMeta> {
    let raw = fs::read_to_string(update_prev_meta_path()).ok()?;
    serde_json::from_str::<PrevMeta>(&raw).ok()
}

pub(super) fn read_pending_update() -> Option<PendingUpdate> {
    let raw = fs::read_to_string(update_pending_path()).ok()?;
    serde_json::from_str::<PendingUpdate>(&raw).ok()
}

pub(super) fn write_pending_update(pending: &PendingUpdate) -> Result<(), String> {
    ensure_config_dir().map_err(|e| format!("Failed to create config dir: {e}"))?;
    let content = format!(
        "{}\n",
        serde_json::to_string_pretty(pending).unwrap_or_default()
    );
    write_atomic_file(&update_pending_path(), content.as_bytes(), 0o600)
        .map_err(|e| format!("Failed to write update-pending.json: {e}"))
}

pub(super) fn clear_pending_update() {
    let _ = fs::remove_file(update_pending_path());
}

pub(super) fn read_last_error() -> Option<String> {
    let raw = fs::read_to_string(update_last_error_path()).ok()?;
    let parsed = serde_json::from_str::<LastUpdateError>(&raw).ok()?;
    let trimmed = parsed.error.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_string())
    }
}

pub(super) fn record_last_error(message: &str, target_hash: Option<&str>) {
    let _ = ensure_config_dir();
    let payload = LastUpdateError {
        error: message.to_string(),
        target_hash: target_hash.map(str::to_string),
        recorded_at: now_ms(),
    };
    let serialized = format!(
        "{}\n",
        serde_json::to_string_pretty(&payload).unwrap_or_default()
    );
    let _ = write_atomic_file(&update_last_error_path(), serialized.as_bytes(), 0o600);
}

pub(super) fn clear_last_error() {
    let _ = fs::remove_file(update_last_error_path());
}

pub(super) fn rollback_status_snapshot() -> (bool, Option<String>) {
    let prev = prev_daemon_path();
    if !is_executable_file(&prev) {
        return (false, None);
    }
    let running = current_running_hash();
    // Prefer the embedded build hash marker from `.prev` itself as ground truth so a crash
    // between copying `.prev` and rewriting `update-prev.json` never reports a stale hash.
    if let Ok(actual_hash) = extract_embedded_build_hash(&prev) {
        if actual_hash.eq_ignore_ascii_case(&running) {
            return (false, None);
        }
        return (true, Some(actual_hash));
    }
    match read_prev_meta() {
        Some(meta) => {
            if meta.build_hash.eq_ignore_ascii_case(&running) {
                (false, None)
            } else {
                (true, Some(meta.build_hash))
            }
        }
        None => (true, None),
    }
}

pub fn self_update_info() -> DaemonSelfUpdateInfo {
    let (rollback_available, previous_build_hash) = rollback_status_snapshot();
    DaemonSelfUpdateInfo {
        supported: is_self_update_supported(),
        rollback_available,
        previous_build_hash,
        last_error: read_last_error(),
    }
}

pub(super) fn download_to_file(url: &str, dest: &Path) -> Result<(), String> {
    let (tool, ok, stderr) = if let Some(curl_bin) = resolve_system_binary("curl") {
        let allowed_protos = if url.starts_with("https://") {
            "=https"
        } else {
            "=http,https"
        };
        let mut cmd = Command::new(curl_bin);
        cmd.args([
            "-fsSL",
            "--proto",
            allowed_protos,
            "--proto-redir",
            allowed_protos,
            "--retry",
            "3",
            "--connect-timeout",
            "15",
            "--max-time",
            &DOWNLOAD_MAX_TIMEOUT.as_secs().to_string(),
            "-o",
        ])
        .arg(dest)
        .arg("--")
        .arg(url);
        let (ok, _stdout, stderr) = run_command_with_timeout(
            cmd,
            DOWNLOAD_MAX_TIMEOUT + Duration::from_secs(5),
            "downloading release with curl",
        )?;
        ("curl", ok, stderr)
    } else if let Some(wget_bin) = resolve_system_binary("wget") {
        // BusyBox/Alpine compatible flags only (no GNU-only flags).
        // `-T` caps socket connect/read stalls; the parent wall-clock timeout caps slow transfers.
        let mut cmd = Command::new(wget_bin);
        cmd.args(["-q", "-T", WGET_IO_TIMEOUT_SECS, "-O"])
            .arg(dest)
            .arg("--")
            .arg(url);
        let (ok, _stdout, stderr) =
            run_command_with_timeout(cmd, DOWNLOAD_MAX_TIMEOUT, "downloading release with wget")?;
        ("wget", ok, stderr)
    } else {
        return Err("Neither curl nor wget is available on PATH".to_string());
    };

    if !ok {
        let detail = stderr.trim();
        let detail = if detail.is_empty() {
            "non-zero exit status".to_string()
        } else {
            detail.to_string()
        };
        return Err(format!("{tool} failed to download {url}: {detail}"));
    }
    Ok(())
}

fn read_bounded_string(stream: impl Read, max_bytes: u64) -> String {
    let mut buf = Vec::new();
    let _ = stream.take(max_bytes).read_to_end(&mut buf);
    String::from_utf8_lossy(&buf).to_string()
}

fn spawn_retry_etxtbsy(cmd: &mut Command) -> std::io::Result<std::process::Child> {
    for attempt in 0..5 {
        match cmd.spawn() {
            Ok(child) => return Ok(child),
            Err(e) if e.raw_os_error() == Some(libc::ETXTBSY) && attempt < 4 => {
                thread::sleep(Duration::from_millis(20 * (attempt as u64 + 1)));
            }
            Err(e) => return Err(e),
        }
    }
    cmd.spawn()
}

pub(super) fn run_command_with_timeout(
    mut cmd: Command,
    timeout: Duration,
    action: &str,
) -> Result<(bool, String, String), String> {
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    // Isolate the child in its own process group so timeout cleanup kills any grandchildren
    // that inherited stdout/stderr pipes.
    unsafe {
        cmd.pre_exec(|| {
            if libc::setsid() == -1 {
                return Err(std::io::Error::last_os_error());
            }
            Ok(())
        });
    }
    let mut child =
        spawn_retry_etxtbsy(&mut cmd).map_err(|e| format!("Failed to spawn command: {e}"))?;
    let stdout_reader = child
        .stdout
        .take()
        .map(|out| thread::spawn(move || read_bounded_string(out, COMMAND_CAPTURE_MAX_BYTES)));
    let stderr_reader = child
        .stderr
        .take()
        .map(|err| thread::spawn(move || read_bounded_string(err, COMMAND_CAPTURE_MAX_BYTES)));
    let deadline = Instant::now() + timeout;
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let stdout = stdout_reader
                    .and_then(|h| h.join().ok())
                    .unwrap_or_default();
                let stderr = stderr_reader
                    .and_then(|h| h.join().ok())
                    .unwrap_or_default();
                return Ok((status.success(), stdout, stderr));
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    crate::pty::shell::signal_process_group(child.id(), libc::SIGKILL);
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(format!(
                        "Timed out after {}s while {action}",
                        timeout.as_secs()
                    ));
                }
                thread::sleep(Duration::from_millis(25));
            }
            Err(e) => {
                crate::pty::shell::signal_process_group(child.id(), libc::SIGKILL);
                let _ = child.kill();
                let _ = child.wait();
                return Err(format!("Failed while {action}: {e}"));
            }
        }
    }
}

pub(super) fn query_binary_hash(path: &Path) -> Result<String, String> {
    let mut cmd = Command::new(path);
    cmd.args(["version", "--hash-only"])
        .env_remove("AGENTSTERM_DAEMON_COMMIT");
    let (ok, stdout, stderr) =
        run_command_with_timeout(cmd, VERIFY_BINARY_TIMEOUT, "verifying binary")?;
    if !ok {
        let err_detail = stderr.trim();
        return Err(format!(
            "Binary verification failed ({} version --hash-only){}",
            path.display(),
            if err_detail.is_empty() {
                String::new()
            } else {
                format!(": {err_detail}")
            }
        ));
    }
    validate_build_hash(stdout.trim())
}

pub(super) fn query_binary_version(path: &Path) -> String {
    let mut cmd = Command::new(path);
    cmd.arg("version").env_remove("AGENTSTERM_DAEMON_COMMIT");
    if let Ok((true, stdout, _)) =
        run_command_with_timeout(cmd, VERIFY_BINARY_TIMEOUT, "querying binary version")
    {
        if let Some(first) = stdout.split_whitespace().next() {
            if !first.is_empty() {
                return first.to_string();
            }
        }
    }
    SERVER_VERSION.to_string()
}

pub(super) fn verify_staged_binary(
    path: &Path,
    expected_hash: Option<&str>,
) -> Result<String, String> {
    let actual_hash = extract_embedded_build_hash(path)?;
    if let Some(expected) = expected_hash.map(str::trim).filter(|s| !s.is_empty()) {
        let expected_norm = validate_build_hash(expected)?;
        if actual_hash != expected_norm {
            return Err(format!(
                "Downloaded daemon build hash {actual_hash} does not match expected hash {expected_norm}"
            ));
        }
    }
    Ok(actual_hash)
}

fn sync_file_data(path: &Path) -> std::io::Result<()> {
    let f = File::open(path)?;
    f.sync_all()
}

pub(super) fn atomic_copy_or_link(src: &Path, dest: &Path, mode: u32) -> Result<(), String> {
    if let (Ok(src_meta), Ok(dest_meta)) = (fs::metadata(src), fs::metadata(dest)) {
        if src_meta.dev() == dest_meta.dev() && src_meta.ino() == dest_meta.ino() {
            return Ok(());
        }
    }
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
    }
    let tmp_name = format!(
        ".{}.tmp.{}.{}",
        dest.file_name().and_then(|n| n.to_str()).unwrap_or("bin"),
        std::process::id(),
        next_atomic_seq()
    );
    let tmp_path = dest.with_file_name(tmp_name);
    let _ = fs::remove_file(&tmp_path);

    let linked = failpoint::check_io("update.copy_or_link_force_copy", dest).is_ok()
        && fs::hard_link(src, &tmp_path).is_ok();
    if !linked {
        if let Err(err) = failpoint::check_io("update.copy_or_link_before_copy", dest)
            .and_then(|()| fs::copy(src, &tmp_path).map(|_| ()))
        {
            let _ = fs::remove_file(&tmp_path);
            return Err(format!(
                "Failed to copy {} to {}: {err}",
                src.display(),
                tmp_path.display()
            ));
        }
        if let Err(err) = fs::set_permissions(&tmp_path, fs::Permissions::from_mode(mode)) {
            let _ = fs::remove_file(&tmp_path);
            return Err(format!("Failed to chmod {}: {err}", tmp_path.display()));
        }
        if let Err((no_cleanup, err)) =
            failpoint::check_crash("update.copy_or_link_before_sync", dest)
        {
            if !no_cleanup {
                let _ = fs::remove_file(&tmp_path);
            }
            return Err(format!(
                "Failed before syncing {}: {err}",
                tmp_path.display()
            ));
        }
        if let Err(err) = sync_file_data(&tmp_path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(format!("Failed to sync {}: {err}", tmp_path.display()));
        }
    }

    if let Err((no_cleanup, err)) =
        failpoint::check_crash("update.copy_or_link_before_rename", dest)
    {
        if !no_cleanup {
            let _ = fs::remove_file(&tmp_path);
        }
        return Err(format!(
            "Failed to atomically replace {}: {err}",
            dest.display()
        ));
    }

    if let Err(err) = fs::rename(&tmp_path, dest) {
        let _ = fs::remove_file(&tmp_path);
        return Err(format!(
            "Failed to atomically replace {}: {err}",
            dest.display()
        ));
    }
    // POSIX rename() is a no-op if tmp_path and dest refer to the same hardlinked inode.
    let _ = fs::remove_file(&tmp_path);
    if let Some(parent) = dest.parent() {
        sync_dir(parent).map_err(|e| format!("Failed to sync {}: {e}", parent.display()))?;
    }
    Ok(())
}

pub(super) fn atomic_move_file(src: &Path, dest: &Path, mode: u32) -> Result<(), String> {
    fs::set_permissions(src, fs::Permissions::from_mode(mode))
        .map_err(|e| format!("Failed to chmod {}: {e}", src.display()))?;
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
    }
    failpoint::check_str("update.move_before_sync", dest)?;
    sync_file_data(src).map_err(|e| format!("Failed to sync {}: {e}", src.display()))?;
    failpoint::check_str("update.move_before_rename", dest)?;
    if fs::rename(src, dest).is_ok() {
        if let Some(parent) = dest.parent() {
            sync_dir(parent).map_err(|e| format!("Failed to sync {}: {e}", parent.display()))?;
        }
        return Ok(());
    }
    atomic_copy_or_link(src, dest, mode)?;
    let _ = fs::remove_file(src);
    Ok(())
}

pub fn download_and_stage<F>(
    version: &str,
    expected_hash: Option<&str>,
    on_phase: F,
) -> Result<StagedBinary, String>
where
    F: Fn(DaemonUpdatePhase),
{
    let validated_version = validate_version_tag(version)?;
    let normalized_expected = match expected_hash.map(str::trim).filter(|s| !s.is_empty()) {
        Some(h) => Some(validate_build_hash(h)?),
        None => None,
    };

    on_phase(DaemonUpdatePhase::Checking);
    let urls = resolve_release_urls(&validated_version)?;
    let test_pubkey_override = env::var(TEST_SIGNING_PUBKEY_ENV)
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let verifying_key = resolve_release_verifying_key(
        urls.is_custom_loopback_http,
        test_pubkey_override.as_deref(),
    )?;

    ensure_config_dir().map_err(|e| format!("Failed to create config dir: {e}"))?;
    let tmp_root = tmp_dir();
    fs::create_dir_all(&tmp_root)
        .map_err(|e| format!("Failed to create {}: {e}", tmp_root.display()))?;
    let _ = fs::set_permissions(&tmp_root, fs::Permissions::from_mode(0o700));
    fs::create_dir_all(bin_dir())
        .map_err(|e| format!("Failed to create {}: {e}", bin_dir().display()))?;

    let work_dir = tmp_root.join(format!(
        "self-update-{}-{}",
        std::process::id(),
        next_atomic_seq()
    ));
    fs::create_dir_all(&work_dir)
        .map_err(|e| format!("Failed to create {}: {e}", work_dir.display()))?;
    let _ = fs::set_permissions(&work_dir, fs::Permissions::from_mode(0o700));
    let _guard = TempDirGuard(work_dir.clone());

    let sha_file = work_dir.join("checksum.sha256");
    download_to_file(&urls.sha_url, &sha_file)?;
    let sig_file = work_dir.join("checksum.sha256.sig");
    download_to_file(&urls.sig_url, &sig_file)?;

    let sha_bytes =
        fs::read(&sha_file).map_err(|e| format!("Failed to read downloaded checksum: {e}"))?;
    let sig_raw = fs::read_to_string(&sig_file)
        .map_err(|e| format!("Failed to read downloaded signature: {e}"))?;
    verify_sha256_signature(&sha_bytes, &sig_raw, &verifying_key)?;

    let sha_raw = String::from_utf8(sha_bytes)
        .map_err(|e| format!("Downloaded checksum file is not valid UTF-8: {e}"))?;
    let expected_sha = parse_sha256_file_for_asset(&sha_raw, Some(urls.asset))?;

    on_phase(DaemonUpdatePhase::Downloading);
    let bin_file = work_dir.join("agentsterm-daemon");
    download_to_file(&urls.bin_url, &bin_file)?;
    let _ = fs::set_permissions(&bin_file, fs::Permissions::from_mode(0o600));

    on_phase(DaemonUpdatePhase::Verifying);
    let actual_sha = compute_file_sha256(&bin_file)?;
    if actual_sha != expected_sha {
        return Err(format!(
            "SHA-256 mismatch for {}: expected {expected_sha}, got {actual_sha}",
            urls.bin_url
        ));
    }

    let build_hash = verify_staged_binary(&bin_file, normalized_expected.as_deref())?;

    let staged_path = staged_daemon_path();
    atomic_move_file(&bin_file, &staged_path, 0o755)?;
    Ok(StagedBinary {
        staged_path,
        build_hash,
        sha256: expected_sha,
    })
}

/// Anti-clobber backup: only overwrites `agentsterm-daemon.prev` when replacing a confirmed-healthy
/// binary (no `update-pending.json`) whose build hash differs from `new_build_hash`.
pub fn backup_current_binary_if_healthy(new_build_hash: &str) -> Result<Option<String>, String> {
    if update_pending_path().exists() {
        log_warn("Skipping .prev backup because an unconfirmed update is still pending");
        return Ok(read_prev_meta().map(|m| m.build_hash));
    }

    let installed = installed_daemon_path();
    let src = if installed.is_file() {
        installed
    } else if let Ok(exe) = env::current_exe() {
        if exe.is_file() {
            exe
        } else {
            return Ok(read_prev_meta().map(|m| m.build_hash));
        }
    } else {
        return Ok(read_prev_meta().map(|m| m.build_hash));
    };

    let current_hash = match read_installed_binary_hash(&src) {
        Ok(h) => h,
        Err(err) => {
            log_warn(&format!(
                "Skipping .prev backup because current binary {} could not be verified: {err}",
                src.display()
            ));
            return Ok(read_prev_meta().map(|m| m.build_hash));
        }
    };

    if current_hash.eq_ignore_ascii_case(new_build_hash) {
        return Ok(read_prev_meta().map(|m| m.build_hash));
    }

    let current_version = query_binary_version(&src);
    let prev_path = prev_daemon_path();
    atomic_copy_or_link(&src, &prev_path, 0o755)?;
    failpoint::check_str("update.backup_after_prev_copy", &prev_path)?;
    let meta = PrevMeta {
        build_hash: current_hash.clone(),
        version: current_version,
        saved_at: now_ms(),
    };
    let serialized = format!(
        "{}\n",
        serde_json::to_string_pretty(&meta).unwrap_or_default()
    );
    if let Err(e) = write_atomic_file(&update_prev_meta_path(), serialized.as_bytes(), 0o600) {
        // Remove any older `update-prev.json` so rollback status never reports a stale hash
        // that disagrees with the newly copied `.prev` binary.
        let _ = fs::remove_file(update_prev_meta_path());
        return Err(format!("Failed to write update-prev.json: {e}"));
    }
    Ok(Some(current_hash))
}

pub(super) fn swap_staged_into_installed(staged_path: &Path) -> Result<PathBuf, String> {
    let dest = installed_daemon_path();
    atomic_move_file(staged_path, &dest, 0o755)?;
    ensure_app_cli_symlinks(&dest);
    Ok(dest)
}

pub fn restore_prev_into_installed() -> Result<PathBuf, String> {
    let prev = prev_daemon_path();
    if !prev.is_file() {
        return Err(format!(
            "No previous daemon backup found at {}",
            prev.display()
        ));
    }
    let dest = installed_daemon_path();
    atomic_copy_or_link(&prev, &dest, 0o755)?;
    ensure_app_cli_symlinks(&dest);
    Ok(dest)
}

fn is_running_under_systemd() -> bool {
    if env_is_one("AGENTSTERM_NO_SYSTEMD") {
        return false;
    }
    env::var("INVOCATION_ID")
        .map(|v| !v.trim().is_empty())
        .unwrap_or(false)
}

pub(super) fn rollback_watch_timeout_secs() -> u64 {
    env::var("AGENTSTERM_ROLLBACK_WATCH_TIMEOUT_SECS")
        .ok()
        .and_then(|s| s.trim().parse::<u64>().ok())
        .filter(|&s| s >= 1)
        .unwrap_or(DEFAULT_ROLLBACK_WATCH_TIMEOUT_SECS)
}

fn open_watchdog_log_stdio() -> (Stdio, Stdio) {
    let _ = ensure_config_dir();
    if let Ok(file) = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .open(daemon_log_path())
    {
        if let Ok(err_file) = file.try_clone() {
            return (Stdio::from(file), Stdio::from(err_file));
        }
    }
    (Stdio::null(), Stdio::null())
}

/// Spawns `cmd` fully detached from the current process via a POSIX double-fork inside
/// `pre_exec` and immediately reaps the intermediate child with `Child::wait`.
///
/// The intermediate child calls `setsid()`, forks the grandchild, and exits immediately via
/// `_exit(0)`. The grandchild that calls `exec` is reparented to PID 1 / the nearest subreaper
/// and can never remain a `<defunct>` zombie owned by the caller (even across in-place `execv()`).
///
/// Rust's internal `O_CLOEXEC` error pipe stays open in the grandchild until `exec` succeeds
/// (or reports `errno` on failure), so `exec` errors still propagate cleanly while reaping the
/// intermediate child in both success and error paths.
pub(super) fn spawn_fully_detached(cmd: &mut Command) -> std::io::Result<()> {
    unsafe {
        cmd.pre_exec(|| {
            if libc::setsid() == -1 {
                return Err(std::io::Error::last_os_error());
            }
            match libc::fork() {
                -1 => Err(std::io::Error::last_os_error()),
                0 => Ok(()),
                _ => libc::_exit(0),
            }
        });
    }
    let mut child = spawn_retry_etxtbsy(cmd)?;
    let _ = child.wait();
    Ok(())
}

pub(super) fn spawn_rollback_watchdog(host: &str, port: u16, target_hash: &str) {
    let prev = prev_daemon_path();
    if !is_executable_file(&prev) {
        log_warn("Cannot spawn rollback-watch: no executable agentsterm-daemon.prev backup");
        return;
    }

    let timeout = rollback_watch_timeout_secs();
    let use_systemd = is_running_under_systemd();

    let mut watch_args: Vec<String> = vec![
        "rollback-watch".to_string(),
        "--host".to_string(),
        host.to_string(),
        "--port".to_string(),
        port.to_string(),
        "--target-hash".to_string(),
        target_hash.to_string(),
        "--timeout".to_string(),
        timeout.to_string(),
    ];
    if use_systemd {
        watch_args.push("--systemd".to_string());
    }

    if use_systemd {
        if let Some(systemd_run) = resolve_system_binary("systemd-run") {
            let (out_io, err_io) = open_watchdog_log_stdio();
            let mut cmd = Command::new(systemd_run);
            cmd.args(["--user", "--scope", "--quiet", "--collect", "--"])
                .arg(&prev)
                .args(&watch_args)
                .env_remove("AGENTSTERM_DAEMON_COMMIT")
                .stdin(Stdio::null())
                .stdout(out_io)
                .stderr(err_io);
            match spawn_fully_detached(&mut cmd) {
                Ok(()) => {
                    log_info("Spawned rollback-watch in isolated systemd --user scope");
                    return;
                }
                Err(err) => {
                    log_warn(&format!(
                        "systemd-run --user --scope failed ({err}); falling back to setsid for rollback-watch"
                    ));
                }
            }
        }
    }

    let (out_io, err_io) = open_watchdog_log_stdio();
    let mut cmd = Command::new(&prev);
    cmd.args(&watch_args)
        .env_remove("AGENTSTERM_DAEMON_COMMIT")
        .stdin(Stdio::null())
        .stdout(out_io)
        .stderr(err_io);
    if let Err(err) = spawn_fully_detached(&mut cmd) {
        log_warn(&format!("Failed to spawn rollback-watch watchdog: {err}"));
    } else {
        log_info("Spawned detached rollback-watch watchdog");
    }
}

fn cleanup_stale_update_artifacts() {
    sweep_stale_tmp_files(&agents_term_home(), true);
    sweep_stale_tmp_files(&bin_dir(), true);
    let Ok(entries) = fs::read_dir(tmp_dir()) else {
        return;
    };
    let my_pid = std::process::id() as i32;
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        let Some(rest) = name.strip_prefix("self-update-") else {
            continue;
        };
        let Some(pid) = rest
            .split('-')
            .next()
            .and_then(|s| s.parse::<i32>().ok())
            .filter(|&p| p > 0)
        else {
            continue;
        };
        let stale = if pid == my_pid {
            true
        } else {
            unsafe { libc::kill(pid, 0) != 0 }
        };
        if stale {
            let _ = fs::remove_dir_all(entry.path());
        }
    }
}

/// Startup crash-loop guard called in `serve` right after acquiring `DaemonLock`.
/// If `update-pending.json` shows `attempts >= 2`, restores `.prev` and returns a `RestartPlan`
/// to `execv()` `.prev`; otherwise increments `attempts`.
pub fn check_startup_crash_loop_guard(
    serve_args: &[String],
) -> Result<Option<RestartPlan>, String> {
    cleanup_stale_update_artifacts();

    let pending_path = update_pending_path();
    if !pending_path.exists() {
        return Ok(None);
    }
    let Some(mut pending) = read_pending_update() else {
        clear_pending_update();
        return Ok(None);
    };

    let running = current_running_hash();
    // If we crashed after writing `update-pending.json` before the binary swap, or crashed
    // after restoring `.prev` before clearing `update-pending.json`, the running and installed
    // binary already match `previous_hash` (not `target_hash`). Clear the stale pending marker
    // cleanly without triggering a bogus crash-loop rollback.
    if !pending.target_hash.eq_ignore_ascii_case(&running)
        && pending
            .previous_hash
            .as_deref()
            .is_some_and(|prev| prev.eq_ignore_ascii_case(&running))
    {
        let installed = installed_daemon_path();
        let installed_is_prev = !installed.is_file()
            || read_installed_binary_hash(&installed)
                .map(|h| h.eq_ignore_ascii_case(&running))
                .unwrap_or(false);
        if installed_is_prev {
            clear_pending_update();
            log_info(&format!(
                "Cleared stale update-pending.json (daemon already running previous build {})",
                &running[..running.len().min(12)]
            ));
            return Ok(None);
        }
    }

    if pending.attempts >= 2 {
        log_error(&format!(
            "Update crash-loop detected for target build {} after {} failed attempts; restoring previous daemon",
            &pending.target_hash[..pending.target_hash.len().min(12)],
            pending.attempts
        ));
        if is_executable_file(&prev_daemon_path()) {
            record_last_error(
                &format!(
                    "Updated daemon ({}) crash-looped on startup; automatically rolled back to previous build.",
                    &pending.target_hash[..pending.target_hash.len().min(12)]
                ),
                Some(&pending.target_hash),
            );
            let restored = restore_prev_into_installed()?;
            failpoint::check_str("update.rollback_after_restore", &restored)?;
            clear_pending_update();
            return Ok(Some(RestartPlan {
                binary_path: restored,
                serve_args: serve_args.to_vec(),
            }));
        }
        clear_pending_update();
        return Ok(None);
    }

    pending.attempts += 1;
    write_pending_update(&pending)?;
    Ok(None)
}

/// Health confirmation called once `StateStore::new()` and `TcpListener::bind()` succeed in `run_daemon`.
pub fn confirm_daemon_healthy() {
    let Some(pending) = read_pending_update() else {
        return;
    };
    let running = current_running_hash();
    if pending.target_hash.eq_ignore_ascii_case(&running)
        || pending.target_hash.eq_ignore_ascii_case(BUILD_HASH)
    {
        clear_pending_update();
        clear_last_error();
        log_info(&format!(
            "Confirmed healthy daemon update ({}); cleared update-pending.json",
            &pending.target_hash[..pending.target_hash.len().min(12)]
        ));
    } else if pending
        .previous_hash
        .as_deref()
        .is_some_and(|prev| prev.eq_ignore_ascii_case(&running))
    {
        clear_pending_update();
        log_info(&format!(
            "Confirmed daemon healthy on previous build ({}); cleared stale update-pending.json",
            &running[..running.len().min(12)]
        ));
    }
}

fn read_pid_file(path: &Path) -> Option<i32> {
    fs::read_to_string(path)
        .ok()?
        .lines()
        .next()?
        .trim()
        .parse::<i32>()
        .ok()
        .filter(|&p| p > 1)
}

pub(super) fn stop_stuck_daemon_for_this_home() {
    let my_pid = std::process::id() as i32;
    let home = agents_term_home();
    let lock_path = daemon_lock_path();
    let mut pids = HashSet::new();
    if is_daemon_lock_held(&lock_path) {
        if let Some(p) = read_pid_file(&lock_path) {
            pids.insert(p);
        }
    }
    if let Some(p) = read_pid_file(&daemon_pid_path()) {
        pids.insert(p);
    }
    for pid in pids {
        if pid != my_pid {
            if is_daemon_process_for_home(pid, &home) {
                log_warn(&format!(
                    "rollback-watch stopping stuck daemon pid {pid} for this AGENTSTERM_HOME"
                ));
                let _ = kill_pid_gracefully(pid, &home);
            } else {
                log_warn(&format!(
                    "rollback-watch ignoring stale pid {pid} (not an agentsterm-daemon for {})",
                    home.display()
                ));
            }
        }
    }
}

pub(super) fn rollback_watch_restore_and_clear(
    reason: &str,
    target_hash: &str,
) -> Result<PathBuf, String> {
    log_error(&format!("rollback-watch: {reason}"));
    record_last_error(reason, Some(target_hash));

    let restored = restore_prev_into_installed()
        .map_err(|err| format!("rollback-watch failed to restore .prev: {err}"))?;
    // Clear `update-pending.json` only AFTER `.prev` is atomically restored into the installed path,
    // so a failed restore never disables the startup crash-loop guard.
    failpoint::check_str("update.rollback_after_restore", &restored)
        .map_err(|err| format!("rollback-watch interrupted after restore: {err}"))?;
    clear_pending_update();
    Ok(restored)
}
