//! Fault-injection tests: an update or rollback interrupted at any step must leave a runnable
//! daemon and recover.

use super::*;
use crate::sys::config::{
    bin_dir, config_path, installed_daemon_path, load_or_create_config, next_atomic_seq,
    prev_daemon_path, save_config, staged_daemon_path, tmp_dir, update_pending_path,
    update_prev_meta_path, write_atomic_file, DaemonConfig,
};
use crate::sys::failpoint::{self, FailAction};
use crate::sys::install::ensure_app_cli_symlinks;
use crate::sys::util::now_ms;
use std::env;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;

const H1: &str = "1111111111111111111111111111111111111111";
const H2: &str = "2222222222222222222222222222222222222222";
const H3: &str = "3333333333333333333333333333333333333333";

/// Isolated `AGENTSTERM_HOME` + `AGENTSTERM_DAEMON_COMMIT` guard serialized via `failpoint::env_lock()`.
struct UpdateCrashEnv {
    _lock: std::sync::MutexGuard<'static, ()>,
    home: PathBuf,
    prev_home: Option<String>,
    prev_commit: Option<String>,
}

impl UpdateCrashEnv {
    fn new(tag: &str, running_hash: &str) -> Self {
        let lock = failpoint::env_lock();
        let home = env::temp_dir().join(format!(
            "agentsterm-upd-crash-{tag}-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(home.join("bin")).unwrap();
        let prev_home = env::var("AGENTSTERM_HOME").ok();
        let prev_commit = env::var("AGENTSTERM_DAEMON_COMMIT").ok();
        env::set_var("AGENTSTERM_HOME", &home);
        env::set_var("AGENTSTERM_DAEMON_COMMIT", running_hash);
        Self {
            _lock: lock,
            home,
            prev_home,
            prev_commit,
        }
    }

    fn set_running_hash(&self, hash: &str) {
        env::set_var("AGENTSTERM_DAEMON_COMMIT", hash);
    }
}

impl Drop for UpdateCrashEnv {
    fn drop(&mut self) {
        match &self.prev_home {
            Some(v) => env::set_var("AGENTSTERM_HOME", v),
            None => env::remove_var("AGENTSTERM_HOME"),
        }
        match &self.prev_commit {
            Some(v) => env::set_var("AGENTSTERM_DAEMON_COMMIT", v),
            None => env::remove_var("AGENTSTERM_DAEMON_COMMIT"),
        }
        let _ = fs::remove_dir_all(&self.home);
    }
}

fn write_marked_fake_daemon(path: &Path, hash: &str, version: &str) {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).unwrap();
    }
    let script = format!(
        "#!/bin/sh\n# AGENTSTERM_BUILD_HASH_V1:{hash}:END\n\
         if [ \"$1\" = \"version\" ] && [ \"$2\" = \"--hash-only\" ]; then echo \"{hash}\"; exit 0; fi\n\
         if [ \"$1\" = \"version\" ]; then echo \"{version} {hash}\"; exit 0; fi\n\
         exit 0\n"
    );
    write_atomic_file(path, script.as_bytes(), 0o755).unwrap();
}

fn write_markerless_fake_daemon(path: &Path, hash: &str, version: &str) {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).unwrap();
    }
    let script = format!(
        "#!/bin/sh\n\
         if [ \"$1\" = \"version\" ] && [ \"$2\" = \"--hash-only\" ]; then echo \"{hash}\"; exit 0; fi\n\
         if [ \"$1\" = \"version\" ]; then echo \"{version} {hash}\"; exit 0; fi\n\
         exit 0\n"
    );
    write_atomic_file(path, script.as_bytes(), 0o755).unwrap();
}

fn list_tmp_files(dir: &Path) -> Vec<String> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    entries
        .flatten()
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|n| n.starts_with('.') && n.contains(".tmp."))
        .collect()
}

fn assert_executable_with_hash(path: &Path, expected_hash: &str) {
    assert!(
        is_executable_file(path),
        "expected executable binary at {}",
        path.display()
    );
    assert_eq!(
        read_installed_binary_hash(path).unwrap(),
        expected_hash,
        "binary hash mismatch at {}",
        path.display()
    );
}

#[test]
fn atomic_copy_or_link_and_move_faults_keep_installed_binary_executable_and_clean() {
    let env = UpdateCrashEnv::new("copy-move", H1);
    let installed = installed_daemon_path();
    let staged = staged_daemon_path();
    write_marked_fake_daemon(&installed, H1, "0.3.1");
    write_marked_fake_daemon(&staged, H2, "0.3.2");

    // Force the copy path (simulating cross-filesystem EXDEV) and inject ENOSPC/EIO at every step.
    let force_copy = failpoint::arm(
        "update.copy_or_link_force_copy",
        &env.home,
        FailAction::Errno(libc::EXDEV),
    );
    for (point, action) in [
        (
            "update.copy_or_link_before_copy",
            FailAction::Errno(libc::ENOSPC),
        ),
        (
            "update.copy_or_link_before_sync",
            FailAction::Errno(libc::EIO),
        ),
        (
            "update.copy_or_link_before_rename",
            FailAction::Errno(libc::ENOSPC),
        ),
    ] {
        let g = failpoint::arm(point, &env.home, action);
        assert!(atomic_copy_or_link(&staged, &installed, 0o755).is_err());
        assert!(g.hits() >= 1, "failpoint {point} did not fire");
        drop(g);
        assert_executable_with_hash(&installed, H1);
        assert!(
            list_tmp_files(&bin_dir()).is_empty(),
            "leaked temp file in bin/ after {point}"
        );
    }

    // Simulated SIGKILL during copy leaves a `.tmp.*` file in bin/ while keeping installed v1 intact;
    // startup cleanup sweeps the `.tmp.*` file cleanly.
    let crash_g = failpoint::arm(
        "update.copy_or_link_before_rename",
        &env.home,
        FailAction::CrashNoCleanup,
    );
    assert!(atomic_copy_or_link(&staged, &installed, 0o755).is_err());
    assert!(crash_g.hits() >= 1);
    drop(crash_g);
    drop(force_copy);
    assert_executable_with_hash(&installed, H1);
    assert!(!list_tmp_files(&bin_dir()).is_empty());

    assert!(check_startup_crash_loop_guard(&[]).unwrap().is_none());
    assert!(
        list_tmp_files(&bin_dir()).is_empty(),
        "startup guard must sweep orphan .tmp.* files in bin/"
    );
    assert_executable_with_hash(&installed, H1);

    // `atomic_move_file` failures before sync or rename preserve both staged and installed binaries.
    for point in ["update.move_before_sync", "update.move_before_rename"] {
        let g = failpoint::arm(point, &env.home, FailAction::Errno(libc::EIO));
        assert!(atomic_move_file(&staged, &installed, 0o755).is_err());
        assert!(g.hits() >= 1, "failpoint {point} did not fire");
        drop(g);
        assert_executable_with_hash(&installed, H1);
        assert_executable_with_hash(&staged, H2);
    }
}

#[test]
fn backup_crash_between_prev_copy_and_meta_write_never_misreports_rollback_hash() {
    // Case A: Real embedded-marker binaries — even if crash occurs after copying `.prev` and
    // before writing `update-prev.json`, `rollback_status_snapshot()` reads `.prev`'s embedded
    // marker directly and never returns a stale hash.
    {
        let env = UpdateCrashEnv::new("backup-desync-marked", H2);
        write_marked_fake_daemon(&installed_daemon_path(), H1, "0.3.1");
        backup_current_binary_if_healthy(H2).unwrap();
        assert_eq!(read_prev_meta().unwrap().build_hash, H1);

        // Simulate v2 confirmed healthy, now backing up v2 before updating to v3, crashing after `.prev` copy.
        write_marked_fake_daemon(&installed_daemon_path(), H2, "0.3.2");
        let g = failpoint::arm(
            "update.backup_after_prev_copy",
            &env.home,
            FailAction::CrashNoCleanup,
        );
        assert!(backup_current_binary_if_healthy(H3).is_err());
        assert_eq!(g.hits(), 1);
        drop(g);

        // `.prev` now contains H2 while `update-prev.json` still says H1.
        // While still running H2, rollback must NOT falsely report H1 as available!
        assert_eq!(rollback_status_snapshot(), (false, None));
        // If running H3, rollback must report ground-truth H2 (not stale H1)!
        env.set_running_hash(H3);
        assert_eq!(rollback_status_snapshot(), (true, Some(H2.to_string())));
    }

    // Case B: Markerless legacy binaries — when `write_atomic_file(&update_prev_meta_path())`
    // fails with ENOSPC, stale `update-prev.json` is cleared rather than left pointing at H1.
    {
        let env = UpdateCrashEnv::new("backup-desync-markerless", H2);
        write_markerless_fake_daemon(&installed_daemon_path(), H1, "0.3.1");
        backup_current_binary_if_healthy(H2).unwrap();
        assert_eq!(read_prev_meta().unwrap().build_hash, H1);

        write_markerless_fake_daemon(&installed_daemon_path(), H2, "0.3.2");
        let g = failpoint::arm(
            "atomic_write.write",
            update_prev_meta_path(),
            FailAction::Errno(libc::ENOSPC),
        );
        assert!(backup_current_binary_if_healthy(H3).is_err());
        assert_eq!(g.hits(), 1);
        drop(g);

        assert!(
            read_prev_meta().is_none(),
            "stale update-prev.json must be removed when writing new metadata fails"
        );
        env.set_running_hash(H3);
        assert_eq!(rollback_status_snapshot(), (true, None));
    }
}

#[test]
fn prepare_update_writes_pending_before_swap_and_recovers_from_every_crash_point() {
    let env = UpdateCrashEnv::new("update-ordering", H1);
    let installed = installed_daemon_path();
    let staged = staged_daemon_path();
    write_marked_fake_daemon(&installed, H1, "0.3.1");
    write_marked_fake_daemon(&staged, H2, "0.3.2");

    // 1. ENOSPC writing `update-pending.json` aborts BEFORE swapping the installed binary.
    let pending_enospc = failpoint::arm(
        "atomic_write.write",
        update_pending_path(),
        FailAction::Errno(libc::ENOSPC),
    );
    assert!(prepare_staged_update_for_restart(&staged, H2).is_err());
    assert_eq!(pending_enospc.hits(), 1);
    drop(pending_enospc);
    assert_executable_with_hash(&installed, H1);
    assert_executable_with_hash(&staged, H2);
    assert!(!update_pending_path().exists());

    // 2. Crash AFTER `update-pending.json` write and BEFORE binary swap:
    //    installed is STILL H1, `update-pending.json` exists with target=H2, previous=H1.
    let pre_swap_crash = failpoint::arm(
        "update.restart_after_pending_write",
        &env.home,
        FailAction::CrashNoCleanup,
    );
    assert!(prepare_staged_update_for_restart(&staged, H2).is_err());
    assert_eq!(pre_swap_crash.hits(), 1);
    drop(pre_swap_crash);
    assert_executable_with_hash(&installed, H1);
    assert!(update_pending_path().is_file());

    // Next boot of H1 detects running==installed==previous_hash and clears stale `update-pending.json`
    // without triggering a bogus crash-loop rollback.
    assert!(check_startup_crash_loop_guard(&[]).unwrap().is_none());
    assert!(
        !update_pending_path().exists(),
        "stale pre-swap update-pending.json should be cleared when H1 restarts"
    );
    assert_executable_with_hash(&installed, H1);

    // 3. EIO during `swap_staged_into_installed` rolls back `update-pending.json` and keeps H1 intact.
    let swap_eio = failpoint::arm(
        "update.move_before_rename",
        &env.home,
        FailAction::Errno(libc::EIO),
    );
    assert!(prepare_staged_update_for_restart(&staged, H2).is_err());
    assert_eq!(swap_eio.hits(), 1);
    drop(swap_eio);
    assert_executable_with_hash(&installed, H1);
    assert!(
        !update_pending_path().exists(),
        "failed swap must not leave orphan update-pending.json"
    );

    // 4. Crash AFTER swap and BEFORE watchdog/execv:
    //    installed is now H2, `.prev` is H1, AND `update-pending.json` is already durable on disk!
    let post_swap_crash = failpoint::arm(
        "update.restart_after_swap",
        &env.home,
        FailAction::CrashNoCleanup,
    );
    assert!(prepare_staged_update_for_restart(&staged, H2).is_err());
    assert_eq!(post_swap_crash.hits(), 1);
    drop(post_swap_crash);
    assert_executable_with_hash(&installed, H2);
    assert_executable_with_hash(&prev_daemon_path(), H1);
    let pending = read_pending_update().expect("update-pending.json must exist after swap");
    assert_eq!(pending.target_hash, H2);
    assert_eq!(pending.previous_hash.as_deref(), Some(H1));
    assert_eq!(pending.attempts, 0);

    // Anti-clobber must protect `.prev` (H1) while H2 is unconfirmed!
    backup_current_binary_if_healthy(H3).unwrap();
    assert_executable_with_hash(&prev_daemon_path(), H1);

    // Simulate H2 crash-looping twice, then triggering automatic rollback on the 3rd boot.
    env.set_running_hash(H2);
    let serve_args = vec!["serve".to_string()];
    assert!(check_startup_crash_loop_guard(&serve_args)
        .unwrap()
        .is_none());
    assert_eq!(read_pending_update().unwrap().attempts, 1);

    assert!(check_startup_crash_loop_guard(&serve_args)
        .unwrap()
        .is_none());
    assert_eq!(read_pending_update().unwrap().attempts, 2);

    let plan = check_startup_crash_loop_guard(&serve_args)
        .unwrap()
        .expect("3rd boot with attempts==2 must return rollback RestartPlan");
    assert_eq!(plan.binary_path, installed);
    assert_executable_with_hash(&installed, H1);
    assert!(!update_pending_path().exists());
    assert!(read_last_error().unwrap().contains("crash-looped"));
}

#[test]
fn rollback_never_clears_pending_before_restore_and_converges_after_interrupted_rollback() {
    let env = UpdateCrashEnv::new("rollback-ordering", H2);
    write_marked_fake_daemon(&prev_daemon_path(), H1, "0.3.1");
    write_marked_fake_daemon(&installed_daemon_path(), H2, "0.3.2");
    write_pending_update(&PendingUpdate {
        target_hash: H2.to_string(),
        previous_hash: Some(H1.to_string()),
        started_at: now_ms(),
        attempts: 2,
    })
    .unwrap();
    record_last_error("prior error", Some(H2));

    // 1. EIO during `restore_prev_into_installed` in `prepare_rollback_for_restart` MUST leave
    //    `update-pending.json` and `update-last-error.json` intact!
    let restore_eio = failpoint::arm(
        "update.copy_or_link_before_rename",
        &env.home,
        FailAction::Errno(libc::EIO),
    );
    assert!(prepare_rollback_for_restart().is_err());
    assert_eq!(restore_eio.hits(), 1);
    drop(restore_eio);
    assert_executable_with_hash(&installed_daemon_path(), H2);
    assert!(
        update_pending_path().is_file(),
        "failed rollback restore must NOT clear update-pending.json"
    );
    assert!(read_last_error().is_some());

    // 2. Crash AFTER `restore_prev_into_installed` and BEFORE `clear_pending_update` inside
    //    `check_startup_crash_loop_guard`:
    let post_restore_crash = failpoint::arm(
        "update.rollback_after_restore",
        &env.home,
        FailAction::CrashNoCleanup,
    );
    let serve_args = vec!["serve".to_string()];
    assert!(check_startup_crash_loop_guard(&serve_args).is_err());
    assert_eq!(post_restore_crash.hits(), 1);
    drop(post_restore_crash);

    // Installed binary is now restored to H1, while `update-pending.json` is still on disk.
    assert_executable_with_hash(&installed_daemon_path(), H1);
    assert!(update_pending_path().is_file());

    // Next boot runs restored H1: guard sees running==installed==previous_hash, clears pending
    // cleanly, preserves lastError, and keeps H1 intact (idempotent convergence).
    env.set_running_hash(H1);
    assert!(check_startup_crash_loop_guard(&serve_args)
        .unwrap()
        .is_none());
    assert!(!update_pending_path().exists());
    assert_executable_with_hash(&installed_daemon_path(), H1);
    assert!(read_last_error().unwrap().contains("crash-looped"));
}

#[test]
fn crash_loop_guard_handles_corrupt_pending_enospc_missing_prev_and_stale_tmp_sweep() {
    let env = UpdateCrashEnv::new("guard-edge", H2);
    write_marked_fake_daemon(&installed_daemon_path(), H2, "0.3.2");

    // Seed stale artifacts: orphan `.tmp.*` in home & bin/, dead-PID `self-update-*` in tmp/.
    let stale_home_tmp = env.home.join(".update-pending.json.tmp.999999.1");
    let stale_bin_tmp = bin_dir().join(".agentsterm-daemon.tmp.999999.2");
    let stale_work_dir = tmp_dir().join("self-update-999999-3");
    fs::create_dir_all(&stale_work_dir).unwrap();
    fs::write(&stale_home_tmp, b"partial").unwrap();
    fs::write(&stale_bin_tmp, b"partial").unwrap();
    fs::write(stale_work_dir.join("checksum.sha256"), b"partial").unwrap();

    // 1. Corrupt/truncated `update-pending.json` is cleared without panicking, and stale tmp swept.
    fs::write(update_pending_path(), b"{\"targetHash\":\"trunc").unwrap();
    assert!(check_startup_crash_loop_guard(&[]).unwrap().is_none());
    assert!(!update_pending_path().exists());
    assert!(!stale_home_tmp.exists());
    assert!(!stale_bin_tmp.exists());
    assert!(!stale_work_dir.exists());

    // 2. ENOSPC when incrementing `attempts` returns Err and leaves previous valid `update-pending.json` intact.
    write_pending_update(&PendingUpdate {
        target_hash: H2.to_string(),
        previous_hash: Some(H1.to_string()),
        started_at: now_ms(),
        attempts: 0,
    })
    .unwrap();
    let enospc = failpoint::arm(
        "atomic_write.write",
        update_pending_path(),
        FailAction::Errno(libc::ENOSPC),
    );
    assert!(check_startup_crash_loop_guard(&[]).is_err());
    assert_eq!(enospc.hits(), 1);
    drop(enospc);
    assert_eq!(read_pending_update().unwrap().attempts, 0);

    // 3. `attempts >= 2` with non-executable `.prev` clears `update-pending.json` safely.
    write_marked_fake_daemon(&prev_daemon_path(), H1, "0.3.1");
    fs::set_permissions(prev_daemon_path(), fs::Permissions::from_mode(0o644)).unwrap();
    write_pending_update(&PendingUpdate {
        target_hash: H2.to_string(),
        previous_hash: Some(H1.to_string()),
        started_at: now_ms(),
        attempts: 2,
    })
    .unwrap();
    assert!(check_startup_crash_loop_guard(&[]).unwrap().is_none());
    assert!(!update_pending_path().exists());
    // Installed H2 was never clobbered with non-executable `.prev`.
    assert_executable_with_hash(&installed_daemon_path(), H2);

    // 4. `confirm_daemon_healthy` clears pending when running matches previous_hash (preserving last_error).
    record_last_error("rolled back", Some(H2));
    write_pending_update(&PendingUpdate {
        target_hash: H2.to_string(),
        previous_hash: Some(H1.to_string()),
        started_at: now_ms(),
        attempts: 1,
    })
    .unwrap();
    env.set_running_hash(H1);
    confirm_daemon_healthy();
    assert!(!update_pending_path().exists());
    assert_eq!(read_last_error().as_deref(), Some("rolled back"));
}

#[test]
fn ensure_app_cli_symlinks_cleans_up_temp_symlink_on_rename_fault() {
    let _env = UpdateCrashEnv::new("symlink-fault", H1);
    let installed = installed_daemon_path();
    write_marked_fake_daemon(&installed, H1, "0.3.1");
    ensure_app_cli_symlinks(&installed);
    let link_path = bin_dir().join("agents_term_app_cli");
    assert!(link_path
        .symlink_metadata()
        .unwrap()
        .file_type()
        .is_symlink());

    let guard = failpoint::arm(
        "install.symlink_before_rename",
        &link_path,
        FailAction::Errno(libc::EIO),
    );
    ensure_app_cli_symlinks(&installed);
    assert_eq!(guard.hits(), 1);
    drop(guard);

    assert!(
        list_tmp_files(&bin_dir()).is_empty(),
        "failed symlink rename leaked temp symlink: {:?}",
        list_tmp_files(&bin_dir())
    );
    assert!(link_path
        .symlink_metadata()
        .unwrap()
        .file_type()
        .is_symlink());
}

#[test]
fn load_or_create_config_preserves_disk_token_on_eio_and_quarantines_corrupt_json() {
    let env = UpdateCrashEnv::new("config-fault", H1);
    let original = DaemonConfig {
        token: "stable-paired-token-12345".to_string(),
        host: Some("100.64.0.1".to_string()),
        port: Some(7501),
    };
    save_config(&original).unwrap();

    // 1. Transient EIO reading `config.json` must NOT overwrite the on-disk pairing token.
    let eio_guard = failpoint::arm("config.read", config_path(), FailAction::Errno(libc::EIO));
    let ephemeral = load_or_create_config();
    assert_eq!(eio_guard.hits(), 1);
    drop(eio_guard);
    assert_ne!(ephemeral.token, original.token);

    // Once EIO clears, the original paired token is still intact on disk!
    let reloaded = load_or_create_config();
    assert_eq!(reloaded.token, original.token);
    assert_eq!(reloaded.host, original.host);
    assert_eq!(reloaded.port, original.port);

    // 2. Corrupt/truncated `config.json` is quarantined to `config.json.corrupt.*` and replaced cleanly.
    fs::write(config_path(), b"{\"token\":\"trunc").unwrap();
    let regenerated = load_or_create_config();
    assert!(!regenerated.token.is_empty());
    let backups: Vec<String> = fs::read_dir(&env.home)
        .unwrap()
        .flatten()
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|n| n.starts_with("config.json.corrupt."))
        .collect();
    assert!(
        !backups.is_empty(),
        "expected corrupt config.json to be quarantined"
    );
    assert_eq!(
        fs::read(env.home.join(&backups[0])).unwrap(),
        b"{\"token\":\"trunc"
    );
    // Newly saved config.json parses cleanly.
    assert_eq!(load_or_create_config().token, regenerated.token);
}

#[test]
fn rollback_watch_restore_preserves_pending_on_restore_failure_and_converges_after_crash() {
    let env = UpdateCrashEnv::new("rb-watch-restore", H2);
    write_marked_fake_daemon(&prev_daemon_path(), H1, "0.3.1");
    write_marked_fake_daemon(&installed_daemon_path(), H2, "0.3.2");
    write_pending_update(&PendingUpdate {
        target_hash: H2.to_string(),
        previous_hash: Some(H1.to_string()),
        started_at: now_ms(),
        attempts: 1,
    })
    .unwrap();

    // 1. EIO during restore records lastError AND keeps `update-pending.json` intact.
    let restore_err = failpoint::arm(
        "update.copy_or_link_before_rename",
        &env.home,
        FailAction::Errno(libc::EIO),
    );
    assert!(rollback_watch_restore_and_clear("watchdog timeout", H2).is_err());
    assert_eq!(restore_err.hits(), 1);
    drop(restore_err);
    assert!(
        update_pending_path().is_file(),
        "rollback-watch must not clear update-pending.json when restore fails"
    );
    assert_eq!(read_last_error().as_deref(), Some("watchdog timeout"));
    assert_executable_with_hash(&installed_daemon_path(), H2);

    // 2. Crash between restore and pending clear restores H1 and converges cleanly on next boot.
    let post_restore = failpoint::arm(
        "update.rollback_after_restore",
        &env.home,
        FailAction::CrashNoCleanup,
    );
    assert!(rollback_watch_restore_and_clear("watchdog timeout 2", H2).is_err());
    assert_eq!(post_restore.hits(), 1);
    drop(post_restore);
    assert_executable_with_hash(&installed_daemon_path(), H1);
    assert!(update_pending_path().is_file());

    env.set_running_hash(H1);
    assert!(check_startup_crash_loop_guard(&[]).unwrap().is_none());
    assert!(!update_pending_path().exists());
    assert_eq!(read_last_error().as_deref(), Some("watchdog timeout 2"));
}
