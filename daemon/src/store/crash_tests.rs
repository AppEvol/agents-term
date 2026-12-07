use super::*;
use crate::sys::config::tab_dir_under;
use crate::sys::failpoint::{self, FailAction};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Instant;

struct CrashHome(PathBuf);

impl CrashHome {
    fn new(tag: &str) -> Self {
        Self(std::env::temp_dir().join(format!("agentsterm-crash-{tag}-{}", rand_hex(12))))
    }

    fn files(&self) -> StoreFiles {
        StoreFiles::new(self.0.clone())
    }
}

impl Drop for CrashHome {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn create_tab(store: &StateStore) -> String {
    store
        .create_tab("shell", None, None, None, None, None, None)
        .unwrap()
        .id
}

fn sample_msg(id: &str, text: &str, status: MessageStatus) -> ChatMessage {
    ChatMessage {
        id: id.to_string(),
        tab_id: String::new(),
        role: MessageRole::Assistant,
        text: text.to_string(),
        thinking: None,
        tool_calls: Vec::new(),
        segments: Vec::new(),
        denied_actions: Vec::new(),
        permission_mode: None,
        status,
        error: None,
        usage: None,
        created_at: 1,
        updated_at: 1,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: Vec::new(),
        exit_code: None,
        model: None,
        sign_in_command: None,
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
    }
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

fn list_corrupt_backups(dir: &Path, prefix: &str) -> Vec<String> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    entries
        .flatten()
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|n| n.starts_with(prefix) && n.contains(".corrupt."))
        .collect()
}

#[test]
fn write_atomic_file_enospc_eio_and_torn_writes_preserve_prior_bytes_and_leak_no_temps() {
    let home = CrashHome::new("atomic-faults");
    let target = home.0.join("state.json");
    let v1 = br#"{"version":1,"payload":"known-good"}"#;
    let v2 = br#"{"version":2,"payload":"replacement-payload-longer"}"#;

    // Baseline commit invokes directory fsync.
    let sync_probe = failpoint::arm(
        "fs.sync_dir",
        &home.0,
        FailAction::Hook(Arc::new(|_| Ok(()))),
    );
    write_atomic_file(&target, v1, 0o600).unwrap();
    assert!(
        sync_probe.hits() >= 1,
        "write_atomic_file must fsync parent directory"
    );
    drop(sync_probe);
    assert_eq!(fs::read(&target).unwrap(), v1);

    // Every pre-rename failure point must leave v1 intact and zero `.tmp.*` files behind.
    let pre_rename_cases: &[(&'static str, FailAction)] = &[
        ("atomic_write.create_dir", FailAction::Errno(libc::EACCES)),
        ("atomic_write.before_open", FailAction::Errno(libc::ENOSPC)),
        (
            "atomic_write.write",
            FailAction::TornWrite {
                keep_bytes: 0,
                skip_cleanup: false,
                errno: libc::ENOSPC,
            },
        ),
        (
            "atomic_write.write",
            FailAction::TornWrite {
                keep_bytes: 1,
                skip_cleanup: false,
                errno: libc::ENOSPC,
            },
        ),
        (
            "atomic_write.write",
            FailAction::TornWrite {
                keep_bytes: v2.len() / 2,
                skip_cleanup: false,
                errno: libc::EIO,
            },
        ),
        (
            "atomic_write.write",
            FailAction::TornWrite {
                keep_bytes: v2.len() - 1,
                skip_cleanup: false,
                errno: libc::ENOSPC,
            },
        ),
        ("atomic_write.before_sync", FailAction::Errno(libc::EIO)),
        (
            "atomic_write.before_rename",
            FailAction::Errno(libc::ENOSPC),
        ),
    ];

    for (point, action) in pre_rename_cases {
        let guard = failpoint::arm(point, &home.0, action.clone());
        let err = write_atomic_file(&target, v2, 0o600)
            .expect_err(&format!("expected injected fault at {point}"));
        assert!(guard.hits() >= 1, "failpoint {point} did not fire");
        drop(guard);
        assert_eq!(
            fs::read(&target).unwrap(),
            v1,
            "target file was altered after fault at {point} ({err})"
        );
        assert!(
            list_tmp_files(&home.0).is_empty(),
            "leaked temp files after fault at {point}: {:?}",
            list_tmp_files(&home.0)
        );
    }

    // Post-rename `fs.sync_dir` failure surfaces the error (target already atomically moved to v2).
    let sync_err = failpoint::arm("fs.sync_dir", &home.0, FailAction::Errno(libc::EIO));
    assert!(write_atomic_file(&target, v2, 0o600).is_err());
    assert!(sync_err.hits() >= 1);
    drop(sync_err);
    assert_eq!(fs::read(&target).unwrap(), v2);
    assert!(list_tmp_files(&home.0).is_empty());
}

fn copy_dir_recursive(src: &Path, dst: &Path) {
    fs::create_dir_all(dst).unwrap();
    for entry in fs::read_dir(src).unwrap().flatten() {
        let src_path = entry.path();
        let dst_path = dst.join(entry.file_name());
        if entry.file_type().unwrap().is_dir() {
            copy_dir_recursive(&src_path, &dst_path);
        } else {
            fs::copy(&src_path, &dst_path).unwrap();
        }
    }
}

#[test]
fn simulated_sigkill_torn_write_leaves_temp_file_that_startup_recovery_sweeps() {
    let home = CrashHome::new("sigkill-torn");
    let store = StateStore::open(home.files(), write_atomic_file);
    let tab_id = create_tab(&store);
    let m1 = sample_msg("m1", "committed message", MessageStatus::Complete);
    store.add_message(&tab_id, m1.clone());
    store.save_now().unwrap();

    // Simulate SIGKILL mid-write of messages.json AND before rename of tabs.jsonl
    // (leaving torn/unrenamed `.tmp.*` files behind without cleanup).
    let mpath = home.files().messages_path(&tab_id).unwrap();
    let torn_guard = failpoint::arm(
        "atomic_write.write",
        &mpath,
        FailAction::TornWrite {
            keep_bytes: 17,
            skip_cleanup: true,
            errno: libc::ENOSPC,
        },
    );
    let root_crash = failpoint::arm(
        "atomic_write.before_rename",
        home.files().index_path(),
        FailAction::CrashNoCleanup,
    );
    store.add_message(
        &tab_id,
        sample_msg("m2", "uncommitted crash write", MessageStatus::Complete),
    );
    let _ = store.update_tab(
        &tab_id,
        TabPatch {
            title: Some("Crash Title".to_string()),
            ..Default::default()
        },
    );
    assert!(store.save_now().is_err());
    assert!(torn_guard.hits() >= 1);
    assert!(root_crash.hits() >= 1);

    let tab_dir = mpath.parent().unwrap();
    assert!(
        !list_tmp_files(tab_dir).is_empty(),
        "simulated SIGKILL should leave a torn .tmp.* file on disk"
    );
    assert!(
        !list_tmp_files(&home.files().root).is_empty(),
        "simulated SIGKILL should leave an unrenamed index .tmp.* file on disk"
    );

    // Take an instantaneous disk snapshot at the crash point (before any graceful shutdown flush).
    let crash_snapshot = CrashHome::new("sigkill-snapshot");
    copy_dir_recursive(&home.0, &crash_snapshot.0);
    drop(torn_guard);
    drop(root_crash);
    drop(store);

    // Reopen on the crash snapshot simulates daemon restart right after SIGKILL:
    // - live committed data is intact (m1 only, no torn JSON)
    // - orphan `.tmp.*` files in both `agents_tabs/` and `<tab_id>/` are swept.
    let reopened = StateStore::open(crash_snapshot.files(), write_atomic_file);
    assert_eq!(reopened.get_messages(&tab_id), [m1]);
    assert!(
        list_tmp_files(&crash_snapshot.files().root).is_empty(),
        "startup should sweep stale .tmp.* files in agents_tabs/"
    );
    let snap_tab_dir = tab_dir_under(&crash_snapshot.files().root, &tab_id).unwrap();
    assert!(
        list_tmp_files(&snap_tab_dir).is_empty(),
        "startup should sweep stale .tmp.* files in tab dir"
    );
}

#[test]
fn multi_file_save_faults_preserve_dirty_revisions_and_never_delete_referenced_tab_dirs() {
    // 1. Fault on throughput: messages/workspace/index still persist, throughput retries cleanly.
    {
        let home = CrashHome::new("mf-throughput");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_id = create_tab(&store);
        store.add_message(&tab_id, sample_msg("m1", "hi", MessageStatus::Complete));
        store.record_throughput("codex", "m", 100, 1000);

        let guard = failpoint::arm(
            "store.save_before_throughput",
            &home.0,
            FailAction::Errno(libc::ENOSPC),
        );
        assert!(store.save_now().is_err());
        assert!(guard.hits() >= 1);
        drop(guard);

        assert!(home.files().index_path().is_file());
        assert!(home.files().workspace_path().is_file());
        assert!(home.files().messages_path(&tab_id).unwrap().is_file());
        assert!(!home.files().throughput_path().exists());

        // Retry with no new mutation flushes throughput.
        store.save_now().unwrap();
        let reopened = StateStore::open(home.files(), write_atomic_file);
        assert_eq!(reopened.throughput_rates().len(), 1);
        assert_eq!(reopened.get_messages(&tab_id).len(), 1);
    }

    // 2. Fault on 2nd of 2 dirty tabs' messages.json: 1st persists, 2nd stays dirty and heals.
    {
        let home = CrashHome::new("mf-second-msg");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_a = create_tab(&store);
        let tab_b = create_tab(&store);
        store.save_now().unwrap();

        let msg_a = sample_msg("ma", "alpha", MessageStatus::Complete);
        let msg_b = sample_msg("mb", "beta", MessageStatus::Complete);
        store.add_message(&tab_a, msg_a.clone());
        store.add_message(&tab_b, msg_b.clone());

        let guard = failpoint::arm_once_after(
            "store.save_before_messages",
            &home.0,
            1,
            FailAction::Errno(libc::EIO),
        );
        assert!(store.save_now().is_err());
        assert_eq!(guard.hits(), 1);
        drop(guard);

        // Exactly one tab persisted on the failing pass; retry heals both without another mutation.
        store.save_now().unwrap();
        let reopened = StateStore::open(home.files(), write_atomic_file);
        assert_eq!(reopened.get_messages(&tab_a), [msg_a]);
        assert_eq!(reopened.get_messages(&tab_b), [msg_b]);
    }

    // 3. Fault on workspace.json: index/messages persist, workspace stays dirty and heals on reload.
    {
        let home = CrashHome::new("mf-workspace");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_a = create_tab(&store);
        store.save_now().unwrap();
        let tab_b = create_tab(&store);

        let guard = failpoint::arm(
            "store.save_before_workspace",
            &home.0,
            FailAction::Errno(libc::ENOSPC),
        );
        assert!(store.save_now().is_err());
        assert!(guard.hits() >= 1);
        drop(guard);

        // Reload right after crash: workspace still points to tab_a (valid open tab), both tabs exist.
        let crash_reopened = StateStore::open(home.files(), write_atomic_file);
        assert_eq!(crash_reopened.list_tabs().tabs.len(), 2);
        assert_eq!(
            crash_reopened.list_tabs().active_tab_id.as_deref(),
            Some(tab_a.as_str())
        );

        // Retry on original store updates workspace.json to tab_b.
        store.save_now().unwrap();
        let healed = StateStore::open(home.files(), write_atomic_file);
        assert_eq!(
            healed.list_tabs().active_tab_id.as_deref(),
            Some(tab_b.as_str())
        );
    }

    // 4. Fault before tabs.jsonl MUST NOT run `deleted_tab_dirs` deletions.
    {
        let home = CrashHome::new("mf-index-guards-deletions");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_a = create_tab(&store);
        store.add_message(&tab_a, sample_msg("m1", "keep me", MessageStatus::Complete));
        store.save_now().unwrap();

        // Mark tab_a closed with an expired timestamp so `prune_closed_tabs_locked` schedules its
        // directory for deletion in the same save that rewrites `tabs.jsonl`.
        store.delete_tab(&tab_a).unwrap();
        {
            let mut inner = lock_or_recover(&store.inner);
            inner.closed_tabs[0].closed_at = Some(1);
        }

        let tab_dir = tab_dir_under(&home.files().root, &tab_a).unwrap();
        assert!(tab_dir.is_dir());

        let guard = failpoint::arm(
            "store.save_before_index",
            &home.0,
            FailAction::Errno(libc::ENOSPC),
        );
        assert!(store.save_now().is_err());
        assert!(guard.hits() >= 1);
        drop(guard);

        // Because tabs.jsonl write failed, tab_a is STILL referenced by on-disk tabs.jsonl, so
        // its directory MUST NOT have been deleted!
        assert!(
            tab_dir.join("messages.json").is_file(),
            "tab directory was deleted even though tabs.jsonl rewrite failed!"
        );

        // Once ENOSPC clears, retry writes tabs.jsonl and then removes the expired tab directory.
        store.save_now().unwrap();
        assert!(!tab_dir.exists());
    }

    // 5. Fault mid-deletion (`store.save_remove_tab_dir`): failed dir stays queued and deletes on retry.
    {
        let home = CrashHome::new("mf-del-dir");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_a = create_tab(&store);
        let tab_b = create_tab(&store);
        store.save_now().unwrap();
        store.delete_tab(&tab_a).unwrap();
        store.delete_tab(&tab_b).unwrap();
        {
            let mut inner = lock_or_recover(&store.inner);
            for closed in &mut inner.closed_tabs {
                closed.closed_at = Some(1);
            }
        }

        let guard = failpoint::arm_once_after(
            "store.save_remove_tab_dir",
            &home.0,
            0,
            FailAction::Errno(libc::EIO),
        );
        assert!(store.save_now().is_err());
        assert_eq!(guard.hits(), 1);
        drop(guard);

        let dir_a = tab_dir_under(&home.files().root, &tab_a).unwrap();
        let dir_b = tab_dir_under(&home.files().root, &tab_b).unwrap();
        // Exactly one survived the first pass; retry cleans up the remaining one.
        assert_ne!(dir_a.exists(), dir_b.exists());
        store.save_now().unwrap();
        assert!(!dir_a.exists());
        assert!(!dir_b.exists());
    }
}

#[test]
fn writer_backoff_retries_transient_enospc_and_preserves_concurrent_mutations() {
    let home = CrashHome::new("writer-retry");
    let store = StateStore::open(home.files(), write_atomic_file);
    let tab_id = create_tab(&store);
    let m1 = sample_msg("m1", "first before enospc", MessageStatus::Complete);
    let m2 = sample_msg("m2", "second during enospc", MessageStatus::Complete);
    store.add_message(&tab_id, m1.clone());

    let fail_active = Arc::new(AtomicBool::new(true));
    let fail_flag = Arc::clone(&fail_active);
    let guard = failpoint::arm(
        "atomic_write.write",
        &home.0,
        FailAction::Hook(Arc::new(move |_| {
            if fail_flag.load(Ordering::SeqCst) {
                Err(io::Error::from_raw_os_error(libc::ENOSPC))
            } else {
                Ok(())
            }
        })),
    );

    // Flush fails with ENOSPC, scheduling writer retry.
    assert!(store.save_now().is_err());
    assert!(guard.hits() >= 1);

    // Add a second message while disk is still full, then lift ENOSPC without triggering save_now.
    store.add_message(&tab_id, m2.clone());
    fail_active.store(false, Ordering::SeqCst);

    // Wait for `run_writer`'s automatic retry timer to flush both messages and the index.
    let deadline = Instant::now() + Duration::from_secs(5);
    let mpath = home.files().messages_path(&tab_id).unwrap();
    while Instant::now() < deadline {
        if let Ok(raw) = fs::read_to_string(&mpath) {
            if raw.contains("second during enospc") && home.files().index_path().is_file() {
                break;
            }
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    drop(guard);

    let reopened = StateStore::open(home.files(), write_atomic_file);
    assert_eq!(reopened.get_messages(&tab_id), [m1, m2]);
}

#[test]
fn unreadable_or_corrupt_tabs_jsonl_never_wipes_existing_tab_directories() {
    // Subcase A: transient EIO reading `tabs.jsonl` must NEVER delete tab dirs or overwrite tabs.jsonl.
    {
        let home = CrashHome::new("corrupt-index-eio");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_id = create_tab(&store);
        let msg = sample_msg("m1", "precious history", MessageStatus::Complete);
        store.add_message(&tab_id, msg.clone());
        store.save_now().unwrap();
        let tab_dir = tab_dir_under(&home.files().root, &tab_id).unwrap();
        let attachment_file = tab_dir.join("attachments/pic.png");
        fs::create_dir_all(attachment_file.parent().unwrap()).unwrap();
        fs::write(&attachment_file, b"png-bytes").unwrap();
        drop(store);

        let guard = failpoint::arm(
            "store.read_index",
            home.files().index_path(),
            FailAction::Errno(libc::EIO),
        );
        let reopened_under_eio = StateStore::open(home.files(), write_atomic_file);
        assert_eq!(guard.hits(), 1);
        drop(guard);
        assert!(reopened_under_eio.list_tabs().tabs.is_empty());
        drop(reopened_under_eio);

        // Tab directory, messages.json, attachments, and tabs.jsonl must ALL still be intact!
        assert!(tab_dir.join("messages.json").is_file());
        assert!(attachment_file.is_file());
        assert!(home.files().index_path().is_file());

        // Once EIO clears, full history reloads!
        let recovered = StateStore::open(home.files(), write_atomic_file);
        assert_eq!(recovered.list_tabs().tabs.len(), 1);
        assert_eq!(recovered.get_messages(&tab_id), [msg]);
    }

    // Subcase B: partially corrupt `tabs.jsonl` (1 valid line + 1 truncated line) quarantines
    // index and preserves BOTH tab directories without wiping the corrupted tab's data.
    {
        let home = CrashHome::new("corrupt-index-partial");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_a = create_tab(&store);
        let tab_b = create_tab(&store);
        let msg_a = sample_msg("ma", "keep A", MessageStatus::Complete);
        let msg_b = sample_msg("mb", "keep B", MessageStatus::Complete);
        store.add_message(&tab_a, msg_a.clone());
        store.add_message(&tab_b, msg_b);
        store.save_now().unwrap();
        drop(store);

        let raw = fs::read_to_string(home.files().index_path()).unwrap();
        let mut lines: Vec<&str> = raw.lines().collect();
        assert_eq!(lines.len(), 2);
        // Truncate the second tab's JSON line mid-object.
        let truncated = &lines[1][..lines[1].len() / 2];
        lines[1] = truncated;
        fs::write(home.files().index_path(), format!("{}\n", lines.join("\n"))).unwrap();

        let reopened = StateStore::open(home.files(), write_atomic_file);
        assert_eq!(reopened.list_tabs().tabs.len(), 1);
        assert_eq!(reopened.list_tabs().tabs[0].id, tab_a);
        assert_eq!(reopened.get_messages(&tab_a), [msg_a]);
        assert_eq!(
            reopened.list_tabs().active_tab_id.as_deref(),
            Some(tab_a.as_str())
        );

        // Corrupted tab B's directory MUST NOT have been wiped, and a `.corrupt.*` backup exists.
        let tab_b_dir = tab_dir_under(&home.files().root, &tab_b).unwrap();
        assert!(
            tab_b_dir.join("messages.json").is_file(),
            "corrupted tab's messages.json was wiped during startup!"
        );
        assert!(
            !list_corrupt_backups(&home.files().root, "tabs.jsonl").is_empty(),
            "expected quarantined tabs.jsonl.corrupt.* backup"
        );
    }

    // Subcase C: non-UTF-8 binary garbage in `tabs.jsonl` is quarantined and preserves tab dirs.
    {
        let home = CrashHome::new("corrupt-index-utf8");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_id = create_tab(&store);
        store.add_message(
            &tab_id,
            sample_msg("m1", "survive", MessageStatus::Complete),
        );
        store.save_now().unwrap();
        drop(store);

        fs::write(home.files().index_path(), [0xff, 0xfe, 0xfd, 0x00]).unwrap();
        let reopened = StateStore::open(home.files(), write_atomic_file);
        assert!(reopened.list_tabs().tabs.is_empty());
        assert!(tab_dir_under(&home.files().root, &tab_id)
            .unwrap()
            .join("messages.json")
            .is_file());
        assert!(!list_corrupt_backups(&home.files().root, "tabs.jsonl").is_empty());
    }

    // Subcase D: missing `tabs.jsonl` while `workspace.json` + tab dirs exist must NOT wipe tab dirs.
    {
        let home = CrashHome::new("corrupt-index-missing");
        let store = StateStore::open(home.files(), write_atomic_file);
        let tab_id = create_tab(&store);
        store.add_message(
            &tab_id,
            sample_msg("m1", "survive missing index", MessageStatus::Complete),
        );
        store.save_now().unwrap();
        drop(store);

        fs::remove_file(home.files().index_path()).unwrap();
        let reopened = StateStore::open(home.files(), write_atomic_file);
        assert!(reopened.list_tabs().tabs.is_empty());
        assert!(tab_dir_under(&home.files().root, &tab_id)
            .unwrap()
            .join("messages.json")
            .is_file());
    }
}

#[test]
fn corrupt_workspace_messages_and_throughput_recover_without_panic_or_silent_loss() {
    let home = CrashHome::new("corrupt-files-matrix");
    let store = StateStore::open(home.files(), write_atomic_file);
    let tab_a = create_tab(&store);
    let tab_b = create_tab(&store);
    let m_streaming = sample_msg("ms", "half-streamed", MessageStatus::Streaming);
    let m_good = sample_msg("mg", "intact tab B", MessageStatus::Complete);
    store.add_message(&tab_a, m_streaming);
    store.add_message(&tab_b, m_good.clone());
    let _ = store.update_tab(
        &tab_b,
        TabPatch {
            status: Some(TabStatus::Working),
            status_detail: Some(Some("running tool".to_string())),
            ..Default::default()
        },
    );
    store.save_now().unwrap();
    drop(store);

    // 1. Corrupt workspace.json (truncated), corrupt tab_a messages.json (truncated array),
    //    and corrupt model-throughput.json (truncated JSON), while tab_b remains valid.
    fs::write(
        home.files().workspace_path(),
        r#"{"schemaVersion":1,"active"#,
    )
    .unwrap();
    let mpath_a = home.files().messages_path(&tab_a).unwrap();
    fs::write(&mpath_a, r#"[{"id":"ms","text":"truncated"#).unwrap();
    fs::write(home.files().throughput_path(), b"{broken-json").unwrap();

    let reopened = StateStore::open(home.files(), write_atomic_file);
    let listed = reopened.list_tabs();
    assert_eq!(listed.tabs.len(), 2);
    // workspace.json healed to a valid open tab ID.
    assert!(
        listed.active_tab_id.as_deref() == Some(tab_a.as_str())
            || listed.active_tab_id.as_deref() == Some(tab_b.as_str())
    );
    // Corrupt tab_a messages.json quarantined and loaded as empty; tab_b intact and healed from working -> idle.
    assert!(reopened.get_messages(&tab_a).is_empty());
    assert_eq!(reopened.get_tab(&tab_a).unwrap().message_count, 0);
    assert!(
        !list_corrupt_backups(mpath_a.parent().unwrap(), "messages.json").is_empty(),
        "expected quarantined messages.json.corrupt.* backup"
    );
    assert_eq!(reopened.get_messages(&tab_b), [m_good]);
    let tab_b_rec = reopened.get_tab(&tab_b).unwrap();
    assert_eq!(tab_b_rec.status, TabStatus::Idle);
    assert_eq!(tab_b_rec.status_detail, None);
    assert_eq!(tab_b_rec.message_count, 1);
    assert_eq!(tab_b_rec.last_message_id.as_deref(), Some("mg"));
    assert!(reopened.throughput_rates().is_empty());
    drop(reopened);

    // 2. Transient EIO reading tab_b's messages.json does not panic or overwrite disk file.
    let mpath_b = home.files().messages_path(&tab_b).unwrap();
    let eio_guard = failpoint::arm(
        "store.read_messages",
        &mpath_b,
        FailAction::Errno(libc::EIO),
    );
    let reopened_eio = StateStore::open(home.files(), write_atomic_file);
    assert_eq!(eio_guard.hits(), 1);
    drop(eio_guard);
    assert!(reopened_eio.get_messages(&tab_b).is_empty());
    drop(reopened_eio);
    // On-disk messages.json for tab_b is still intact on the next clean open.
    let clean = StateStore::open(home.files(), write_atomic_file);
    assert_eq!(clean.get_messages(&tab_b).len(), 1);
}

#[test]
fn streaming_message_and_working_tab_heal_atomically_on_restart() {
    let home = CrashHome::new("streaming-heal");
    let store = StateStore::open(home.files(), write_atomic_file);
    let tab_id = store
        .create_tab("claude", Some("Agent"), None, None, None, None, None)
        .unwrap()
        .id;
    let idle_tab_id = store
        .create_tab("claude", Some("Idle Agent"), None, None, None, None, None)
        .unwrap()
        .id;
    let shell_tab_id = create_tab(&store);
    store.add_message(
        &tab_id,
        sample_msg("m_stream", "partial", MessageStatus::Streaming),
    );
    store.add_message(
        &shell_tab_id,
        sample_msg("m_shell_stream", "partial", MessageStatus::Streaming),
    );
    let _ = store.update_tab(
        &tab_id,
        TabPatch {
            status: Some(TabStatus::Working),
            status_detail: Some(Some("thinking".to_string())),
            ..Default::default()
        },
    );
    let _ = store.update_tab(
        &shell_tab_id,
        TabPatch {
            status: Some(TabStatus::Working),
            status_detail: Some(Some("running".to_string())),
            ..Default::default()
        },
    );
    store.save_now().unwrap();
    drop(store);

    let reopened = StateStore::open(home.files(), write_atomic_file);
    let tab = reopened.get_tab(&tab_id).unwrap();
    assert_eq!(tab.status, TabStatus::Idle);
    assert_eq!(tab.status_detail, None);
    assert!(
        tab.interrupted_by_restart,
        "crashed working agent tab must recover with interrupted_by_restart=true"
    );
    assert!(
        !reopened
            .get_tab(&idle_tab_id)
            .unwrap()
            .interrupted_by_restart,
        "idle tab waiting for user input must recover with interrupted_by_restart=false"
    );
    assert!(
        !reopened
            .get_tab(&shell_tab_id)
            .unwrap()
            .interrupted_by_restart,
        "shell tab must never recover with interrupted_by_restart=true"
    );
    let msgs = reopened.get_messages(&tab_id);
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].status, MessageStatus::Interrupted);
    assert_eq!(msgs[0].error.as_deref(), Some(RESTART_INTERRUPTED_REASON));
}

#[test]
fn zero_byte_persisted_files_never_panic_and_heal_cleanly() {
    let home = CrashHome::new("zero-byte-files");
    let store = StateStore::open(home.files(), write_atomic_file);
    let tab_id = create_tab(&store);
    store.add_message(&tab_id, sample_msg("m1", "hello", MessageStatus::Complete));
    store.record_throughput("codex", "m", 100, 1000);
    store.save_now().unwrap();
    drop(store);

    // Truncate workspace.json, messages.json, and model-throughput.json to 0 bytes.
    fs::write(home.files().workspace_path(), b"").unwrap();
    let mpath = home.files().messages_path(&tab_id).unwrap();
    fs::write(&mpath, b"").unwrap();
    fs::write(home.files().throughput_path(), b"").unwrap();

    let reopened = StateStore::open(home.files(), write_atomic_file);
    assert_eq!(reopened.list_tabs().tabs.len(), 1);
    assert_eq!(
        reopened.list_tabs().active_tab_id.as_deref(),
        Some(tab_id.as_str())
    );
    assert!(reopened.get_messages(&tab_id).is_empty());
    assert!(reopened.throughput_rates().is_empty());
    assert!(
        !list_corrupt_backups(mpath.parent().unwrap(), "messages.json").is_empty(),
        "0-byte messages.json should be quarantined"
    );
    // workspace.json and throughput.json are rewritten as valid JSON on recovery.
    assert!(
        serde_json::from_slice::<Value>(&fs::read(home.files().workspace_path()).unwrap()).is_ok()
    );
    assert!(
        serde_json::from_slice::<Value>(&fs::read(home.files().throughput_path()).unwrap()).is_ok()
    );
}
