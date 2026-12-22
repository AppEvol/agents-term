//! Tests of saving, reloading and concurrent changes to the store.

use super::*;
use crate::protocol::{
    MessageRole, MessageSegment, MessageStatus, ShellMode, TabPatch, ToolCallItem, ToolCallStatus,
};
use crate::sys::config::{home_dir, write_atomic_file};
use crate::sys::working_dir::{resolve_abs_path, validate_working_dir_async};
use std::os::unix::fs::MetadataExt;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

const TIMEOUT: Duration = Duration::from_secs(10);

fn real_io(op: WriteOp, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
    match op {
        WriteOp::Atomic => write_atomic_file(path, bytes, mode),
        WriteOp::Append => append_to_file(path, bytes, mode),
    }
}

struct TestHome(PathBuf);

impl TestHome {
    fn new() -> Self {
        Self(std::env::temp_dir().join(format!("agentsterm-save-test-{}", rand_hex(12))))
    }

    fn files(&self) -> StoreFiles {
        StoreFiles::new(self.0.clone())
    }
}

impl Drop for TestHome {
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

fn sample_msg(id: &str, text: &str) -> ChatMessage {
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
        status: MessageStatus::Complete,
        error: None,
        usage: None,
        created_at: 0,
        updated_at: 0,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: Vec::new(),
        exit_code: None,
        model: None,
        sign_in_command: None,
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: None,
    }
}

#[test]
fn failed_message_and_partial_index_retry_without_another_mutation() {
    let home = TestHome::new();
    let fail_writes = Arc::new(AtomicBool::new(true));
    let failing = fail_writes.clone();
    let (saved, retried) = mpsc::channel();
    let store = StateStore::open_hooks(home.files(), move |op, path, bytes, mode| {
        let target = path.ends_with("messages.jsonl") || path.ends_with("tabs.jsonl");
        if target && failing.load(Ordering::SeqCst) {
            return Err(io::Error::other("injected write failure"));
        }
        real_io(op, path, bytes, mode)?;
        if target {
            saved.send(path.to_owned()).unwrap();
        }
        Ok(())
    });
    let id = create_tab(&store);
    let message = sample_msg("one", "first");
    store.add_message(&id, message.clone());
    assert!(store.save_now().is_err());
    assert!(home.files().workspace_path().is_file());
    assert!(!home.files().index_path().exists());
    fail_writes.store(false, Ordering::SeqCst);

    let paths: HashSet<_> = (0..2)
        .map(|_| retried.recv_timeout(TIMEOUT).unwrap())
        .collect();
    assert!(paths.contains(&home.files().messages_path(&id).unwrap()));
    assert!(paths.contains(&home.files().index_path()));
    let reopened = StateStore::open(home.files());
    assert_eq!(reopened.get_messages(&id), [message]);
}

#[test]
fn mutation_during_snapshot_write_survives_following_flush() {
    let home = TestHome::new();
    let pause = Arc::new(AtomicBool::new(false));
    let pause_writer = pause.clone();
    let (started, writing) = mpsc::channel();
    let (release, resume) = mpsc::channel();
    let store = StateStore::open_hooks(home.files(), move |op, path, bytes, mode| {
        if path.ends_with("messages.jsonl") && pause_writer.swap(false, Ordering::SeqCst) {
            started.send(()).unwrap();
            resume.recv_timeout(TIMEOUT).unwrap();
        }
        real_io(op, path, bytes, mode)
    });
    let id = create_tab(&store);
    store.save_now().unwrap();
    pause.store(true, Ordering::SeqCst);
    let first = sample_msg("one", "first");
    let second = sample_msg("two", "second");
    store.add_message(&id, first.clone());
    writing.recv_timeout(TIMEOUT).unwrap();
    store.add_message(&id, second.clone());
    release.send(()).unwrap();
    store.save_now().unwrap();
    let reopened = StateStore::open(home.files());
    assert_eq!(reopened.get_messages(&id), [first, second]);
}

#[test]
fn resolve_abs_path_expands_tilde_and_pop_next_queued_is_fifo() {
    let home = home_dir().to_string_lossy().to_string();
    assert_eq!(resolve_abs_path("~"), resolve_abs_path(&home));
    assert_eq!(
        resolve_abs_path("~/project/sub/.."),
        resolve_abs_path(&format!("{home}/project"))
    );

    let test_home = TestHome::new();
    let store = StateStore::open(test_home.files());
    let tab_id = create_tab(&store);
    assert!(store.pop_next_queued_message(&tab_id).is_none());

    store
        .enqueue_message(&tab_id, "first", None, &[], &[], None, None)
        .unwrap();
    store
        .enqueue_message(&tab_id, "second", None, &[], &[], None, None)
        .unwrap();
    store
        .enqueue_message(&tab_id, "third", None, &[], &[], None, None)
        .unwrap();

    let (tab1, item1, _) = store.pop_next_queued_message(&tab_id).unwrap();
    assert_eq!(item1.text, "first");
    assert_eq!(tab1.queued_messages.len(), 2);
    assert_eq!(tab1.queued_messages[0].text, "second");

    let (tab2, item2, _) = store.pop_next_queued_message(&tab_id).unwrap();
    assert_eq!(item2.text, "second");
    assert_eq!(tab2.queued_messages.len(), 1);

    let (tab3, item3, _) = store.pop_next_queued_message(&tab_id).unwrap();
    assert_eq!(item3.text, "third");
    assert!(tab3.queued_messages.is_empty());
    assert!(store.pop_next_queued_message(&tab_id).is_none());
}

#[test]
fn model_throughput_survives_restart_without_tab_history() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let rates = store
        .record_throughput("codex", "example", 120, 2000)
        .expect("throughput sample should be recorded");
    assert_eq!(rates[0].tokens_per_second, 60.0);
    store.save_now().unwrap();
    assert!(home.files().root.join("model-throughput.json").is_file());
    assert!(!home.files().workspace_path().exists());
    assert!(!home.files().index_path().exists());
    let reopened = StateStore::open(home.files());
    let rates = reopened.throughput_rates();
    assert_eq!(rates.len(), 1);
    assert_eq!(rates[0].model, "example");
    assert_eq!(rates[0].tokens_per_second, 60.0);
}

#[test]
fn legacy_throughput_files_are_discarded_and_rewritten_on_open() {
    for raw in [
        r#"{"claude":{"old-model":[{"at":1795830000000,"tokens":100,"duration_ms":2000000}]}}"#,
        r#"{"version":2,"samples":{"claude":{"old-model":[{"at":1795830000000,"tokens":100,"duration_ms":2000000}]}}}"#,
    ] {
        let home = TestHome::new();
        let files = home.files();
        fs::create_dir_all(&files.root).unwrap();
        fs::write(files.throughput_path(), raw).unwrap();
        let store = StateStore::open(home.files());
        assert!(store.throughput_rates().is_empty());
        store.save_now().unwrap();
        let rewritten: Value =
            serde_json::from_slice(&fs::read(files.throughput_path()).unwrap()).unwrap();
        assert_eq!(rewritten["version"], 3);
    }
}

#[test]
fn concurrent_queue_mutations_do_not_lose_messages() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);

    let per_worker = MAX_QUEUED_MESSAGES_PER_TAB / 8;
    let total = per_worker * 8;
    let threads: Vec<_> = (0..8)
        .map(|worker| {
            let store = store.clone();
            let tab_id = tab_id.clone();
            std::thread::spawn(move || {
                for i in 0..per_worker {
                    let msg = format!("w{worker}-m{i}");
                    store
                        .enqueue_message(&tab_id, &msg, None, &[], &[], None, None)
                        .expect("enqueue_message failed");
                }
            })
        })
        .collect();
    for handle in threads {
        handle.join().unwrap();
    }

    let tab = store.get_tab(&tab_id).unwrap();
    assert_eq!(
        tab.queued_messages.len(),
        total,
        "concurrent enqueue_message lost messages"
    );

    // Once at MAX_QUEUED_MESSAGES_PER_TAB, additional enqueues are rejected cleanly.
    assert_eq!(
        store.enqueue_message(&tab_id, "overflow", None, &[], &[], None, None),
        Err(EnqueueMessageError::QueueFull)
    );

    // Remove one message and pop the rest atomically.
    let first_id = tab.queued_messages[0].id.clone();
    let after_remove = store.remove_queued_message(&tab_id, &first_id).unwrap();
    assert_eq!(after_remove.queued_messages.len(), total - 1);

    let (after_pop, popped) = store.pop_queued_messages(&tab_id).unwrap();
    assert_eq!(popped.len(), total - 1);
    assert!(after_pop.queued_messages.is_empty());
}

#[test]
fn update_queued_message_preserves_order_metadata_skills_and_tracks_orphan_attachments() {
    use crate::protocol::{
        MessageAttachment, MessageReplyRef, MessageRole, MessageSkillInput, PermissionMode,
    };

    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    let att_keep = MessageAttachment {
        id: "att_0000000000000001".to_string(),
        name: "keep.png".to_string(),
        mime_type: "image/png".to_string(),
        bytes: 128,
        path: Some("/tmp/keep.png".to_string()),
    };
    let att_drop = MessageAttachment {
        id: "att_0000000000000002".to_string(),
        name: "drop.png".to_string(),
        mime_type: "image/png".to_string(),
        bytes: 256,
        path: Some("/tmp/drop.png".to_string()),
    };
    let att_shared = MessageAttachment {
        id: "att_0000000000000003".to_string(),
        name: "shared.png".to_string(),
        mime_type: "image/png".to_string(),
        bytes: 512,
        path: Some("/tmp/shared.png".to_string()),
    };
    let skills = vec![MessageSkillInput {
        id: "html-artifacts".to_string(),
        name: "HTML Artifacts".to_string(),
        instructions: "Build HTML artifacts.".to_string(),
    }];
    let reply_ref = MessageReplyRef {
        message_id: "msg_orig".to_string(),
        role: MessageRole::Assistant,
        preview: "Original reply".to_string(),
    };

    let (_, q1) = store
        .enqueue_message(
            &tab_id,
            "first queued",
            Some(PermissionMode::FullAccess),
            &[att_keep.clone(), att_drop.clone(), att_shared.clone()],
            &skills,
            Some(reply_ref.clone()),
            Some("mut-q-1"),
        )
        .unwrap();
    let (_, q2) = store
        .enqueue_message(
            &tab_id,
            "second queued",
            None,
            std::slice::from_ref(&att_shared),
            &[],
            None,
            Some("mut-q-2"),
        )
        .unwrap();

    // Update q1 in place: change text, keep att_keep, drop att_drop and att_shared, clear reply_to.
    let updated = store
        .update_queued_message(
            &tab_id,
            &q1.id,
            "first queued (edited)",
            std::slice::from_ref(&att_keep),
            None,
        )
        .unwrap();

    assert_eq!(updated.tab.queued_messages.len(), 2);
    assert_eq!(updated.tab.queued_messages[0].id, q1.id);
    assert_eq!(updated.tab.queued_messages[1].id, q2.id);
    let edited = &updated.tab.queued_messages[0];
    assert_eq!(edited.text, "first queued (edited)");
    assert_eq!(edited.created_at, q1.created_at);
    assert_eq!(
        edited.override_permission_mode,
        Some(PermissionMode::FullAccess)
    );
    assert_eq!(edited.client_mutation_id.as_deref(), Some("mut-q-1"));
    assert_eq!(edited.skills.len(), 1);
    assert_eq!(edited.skills[0].id, "html-artifacts");
    assert_eq!(edited.attachments, vec![att_keep.clone()]);
    assert_eq!(edited.reply_to, None);

    // Only att_drop is orphaned; att_shared is still referenced by q2 and must not be deleted.
    assert_eq!(updated.removed_attachments, vec![att_drop]);

    // Missing tab or missing queued item returns structured errors.
    assert_eq!(
        store
            .update_queued_message("tab_missing", &q1.id, "x", &[], None)
            .err(),
        Some(UpdateQueuedMessageError::TabNotFound)
    );
    assert_eq!(
        store
            .update_queued_message(&tab_id, "q_missing", "x", &[], None)
            .err(),
        Some(UpdateQueuedMessageError::QueuedMessageNotFound)
    );

    // Persisted state reflects the edit after flushing and reopening, and skill instructions survive.
    store.save_now().unwrap();
    let reopened = StateStore::open(home.files());
    let reopened_tab = reopened.get_tab(&tab_id).unwrap();
    assert_eq!(
        reopened_tab.queued_messages[0].text,
        "first queued (edited)"
    );
    assert_eq!(reopened_tab.queued_messages[0].attachments, vec![att_keep]);

    // In-memory store retains queued_skill_instructions for q1 when popping.
    let (_, popped_q1, popped_skills) = store.pop_next_queued_message(&tab_id).unwrap();
    assert_eq!(popped_q1.id, q1.id);
    assert_eq!(popped_q1.text, "first queued (edited)");
    assert_eq!(popped_skills, skills);
}

#[tokio::test]
async fn append_message_delta_mutates_in_place_and_persists_async() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    let msg = ChatMessage {
        id: "m_stream".to_string(),
        tab_id: tab_id.clone(),
        role: MessageRole::Assistant,
        text: String::new(),
        thinking: Some(String::new()),
        tool_calls: vec![ToolCallItem {
            id: "tc1".to_string(),
            name: "bash".to_string(),
            input_summary: String::new(),
            input_json: None,
            output: Some("keep-me".to_string()),
            status: ToolCallStatus::Done,
            duration_ms: None,
            has_details: false,
        }],
        segments: vec![MessageSegment::tool("tc1")],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: MessageStatus::Streaming,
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
        pinned: false,
        pinned_at: None,
        reply_to: None,
    };
    store.add_message(&tab_id, msg);

    assert!(store
        .append_message_delta(&tab_id, "m_stream", Some("\n\nHello"), Some("Think "), 10)
        .is_some());
    assert!(store
        .append_message_delta(&tab_id, "m_stream", Some(" world"), Some("more"), 20)
        .is_some());
    assert_eq!(store.get_messages(&tab_id)[0].updated_at, 20);
    store.save_now_async().await.unwrap();

    let reopened = StateStore::open(home.files());
    let msgs = reopened.get_messages(&tab_id);
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].text, "\n\nHello world");
    assert_eq!(msgs[0].thinking.as_deref(), Some("Think more"));
    assert_eq!(msgs[0].tool_calls[0].output.as_deref(), Some("keep-me"));
    assert_eq!(
        msgs[0].segments,
        vec![
            MessageSegment::tool("tc1"),
            MessageSegment::text("Hello world"),
        ]
    );
}

#[test]
fn workspace_json_is_not_rewritten_when_only_tab_metadata_or_messages_change() {
    let home = TestHome::new();
    let written = Arc::new(Mutex::new(Vec::<PathBuf>::new()));
    let written_cb = Arc::clone(&written);
    let store = StateStore::open_hooks(home.files(), move |op, path, bytes, mode| {
        real_io(op, path, bytes, mode)?;
        written_cb.lock().unwrap().push(path.to_owned());
        Ok(())
    });

    let ws_path = home.files().workspace_path();
    let index_path = home.files().index_path();

    let tab_a = create_tab(&store);
    store.save_now().unwrap();
    {
        let log = written.lock().unwrap();
        assert!(
            log.contains(&ws_path),
            "initial tab should write workspace.json"
        );
        assert!(
            log.contains(&index_path),
            "initial tab should write tabs.jsonl"
        );
    }

    // Tab metadata, queue, and message updates must NOT rewrite workspace.json.
    written.lock().unwrap().clear();
    store
        .update_tab(
            &tab_a,
            TabPatch {
                title: Some("Renamed".to_string()),
                status: Some(TabStatus::Working),
                unread: Some(true),
                last_message_preview: Some(Some("hi".to_string())),
                ..Default::default()
            },
        )
        .unwrap();
    store
        .enqueue_message(&tab_a, "queued", None, &[], &[], None, None)
        .unwrap();
    let _ = store.pop_next_queued_message(&tab_a).unwrap();
    store.add_message(&tab_a, sample_msg("m1", "hello"));
    assert!(store
        .append_message_delta(&tab_a, "m1", Some(" world"), None, 42)
        .is_some());
    store.save_now().unwrap();
    {
        let log = written.lock().unwrap();
        assert!(
            !log.contains(&ws_path),
            "workspace.json must not be rewritten when active_tab_id did not change: {log:?}"
        );
        assert!(log.contains(&index_path));
        assert!(log.contains(&home.files().messages_path(&tab_a).unwrap()));
    }

    // Creating a second tab changes active_tab_id -> workspace.json IS rewritten.
    written.lock().unwrap().clear();
    let tab_b = create_tab(&store);
    store.save_now().unwrap();
    assert!(written.lock().unwrap().contains(&ws_path));

    // Closing the non-active tab does NOT change active_tab_id -> workspace.json is NOT rewritten.
    written.lock().unwrap().clear();
    store.delete_tab(&tab_a).unwrap();
    store.save_now().unwrap();
    {
        let log = written.lock().unwrap();
        assert!(log.contains(&index_path));
        assert!(
            !log.contains(&ws_path),
            "deleting non-active tab must not rewrite workspace.json: {log:?}"
        );
    }

    // Closing the active tab changes active_tab_id to None -> workspace.json IS rewritten.
    written.lock().unwrap().clear();
    store.delete_tab(&tab_b).unwrap();
    store.save_now().unwrap();
    assert!(written.lock().unwrap().contains(&ws_path));
    let ws: Value = serde_json::from_slice(&fs::read(&ws_path).unwrap()).unwrap();
    assert_eq!(ws["activeTabId"], Value::Null);

    // Reviving a closed tab changes active_tab_id -> workspace.json IS rewritten.
    written.lock().unwrap().clear();
    store.revive_tab(&tab_a).unwrap();
    store.save_now().unwrap();
    assert!(written.lock().unwrap().contains(&ws_path));
    let ws: Value = serde_json::from_slice(&fs::read(&ws_path).unwrap()).unwrap();
    assert_eq!(ws["activeTabId"].as_str(), Some(tab_a.as_str()));
}

#[test]
fn compact_messages_jsonl_roundtrips_and_migrates_legacy_pretty_v1_files() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    let msg = sample_msg("m1", "compact payload");
    store.add_message(&tab_id, msg.clone());
    store.save_now().unwrap();

    let mpath = home.files().messages_path(&tab_id).unwrap();
    let raw = fs::read_to_string(&mpath).unwrap();
    assert!(raw.ends_with('\n'));
    assert_eq!(
        raw.trim_end().lines().count(),
        1,
        "messages.jsonl should write 1 compact JSON object per line, got:\n{raw}"
    );

    let reopened = StateStore::open(home.files());
    assert_eq!(reopened.get_messages(&tab_id), std::slice::from_ref(&msg));
    drop(reopened);

    // Legacy pretty-printed v1 messages.json migrates seamlessly to messages.jsonl.
    fs::remove_file(&mpath).unwrap();
    let legacy_path = home.files().legacy_messages_path(&tab_id).unwrap();
    let legacy_pretty = format!("{}\n", serde_json::to_string_pretty(&[&msg]).unwrap());
    assert!(legacy_pretty.lines().count() > 5);
    fs::write(&legacy_path, legacy_pretty).unwrap();
    let reopened_legacy = StateStore::open(home.files());
    assert_eq!(reopened_legacy.get_messages(&tab_id), [msg]);
    assert!(mpath.is_file());
    assert!(!legacy_path.exists());
}

#[test]
fn startup_recovery_heals_stale_workspace_json() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    store.save_now().unwrap();
    drop(store);

    // Corrupt workspace.json to point at a nonexistent tab.
    fs::write(
        home.files().workspace_path(),
        r#"{"schemaVersion":1,"activeTabId":"tab_nonexistent"}"#,
    )
    .unwrap();

    let reopened = StateStore::open(home.files());
    assert_eq!(
        reopened.list_tabs().active_tab_id.as_deref(),
        Some(tab_id.as_str())
    );
    let ws: Value =
        serde_json::from_slice(&fs::read(home.files().workspace_path()).unwrap()).unwrap();
    assert_eq!(ws["activeTabId"].as_str(), Some(tab_id.as_str()));
    assert_eq!(ws["schemaVersion"].as_u64(), Some(2));
}

#[test]
fn message_count_and_last_message_id_stay_synced_across_persistence_and_revive() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    let initial = store.get_tab(&tab_id).unwrap();
    assert_eq!(initial.message_count, 0);
    assert_eq!(initial.last_message_id, None);

    store.add_message(&tab_id, sample_msg("m1", "first"));
    store.add_message(&tab_id, sample_msg("m2", "second"));
    let updated = store.get_tab(&tab_id).unwrap();
    assert_eq!(updated.message_count, 2);
    assert_eq!(updated.last_message_id.as_deref(), Some("m2"));

    store.save_now().unwrap();
    drop(store);

    let reopened = StateStore::open(home.files());
    let reloaded = reopened.get_tab(&tab_id).unwrap();
    assert_eq!(reloaded.message_count, 2);
    assert_eq!(reloaded.last_message_id.as_deref(), Some("m2"));

    assert!(reopened.delete_tab(&tab_id).is_some());
    let revived = reopened.revive_tab(&tab_id).unwrap();
    assert_eq!(revived.message_count, 2);
    assert_eq!(revived.last_message_id.as_deref(), Some("m2"));
}

#[test]
fn messages_page_supports_limit_before_after_and_unknown_anchor_fallback() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    for i in 1..=25 {
        store.add_message(&tab_id, sample_msg(&format!("m{i}"), &format!("msg {i}")));
    }

    // Latest page of 20.
    let latest = store.get_messages_page(&tab_id, None, None, Some(20));
    assert_eq!(latest.total_count, 25);
    assert!(latest.has_more);
    assert!(!latest.incremental);
    assert_eq!(latest.messages.len(), 20);
    assert_eq!(latest.messages.first().unwrap().id, "m6");
    assert_eq!(latest.messages.last().unwrap().id, "m25");

    // Older page before m6.
    let older = store.get_messages_page(&tab_id, None, Some("m6"), Some(20));
    assert_eq!(older.total_count, 25);
    assert!(!older.has_more);
    assert!(!older.incremental);
    let older_ids: Vec<&str> = older.messages.iter().map(|m| m.id.as_str()).collect();
    assert_eq!(older_ids, vec!["m1", "m2", "m3", "m4", "m5"]);

    // Incremental after seq 25 (current) -> empty delta.
    let unchanged = store.get_messages_page(&tab_id, Some(25), None, Some(20));
    assert!(unchanged.incremental);
    assert_eq!(unchanged.total_count, 25);
    assert!(unchanged.messages.is_empty());
    assert_eq!(unchanged.prev_message_id.as_deref(), Some("m25"));

    // Incremental after seq 23 -> only m24 and m25 with prev_message_id = m23.
    let delta = store.get_messages_page(&tab_id, Some(23), None, Some(20));
    assert!(delta.incremental);
    assert!(delta.has_more);
    assert_eq!(delta.prev_message_id.as_deref(), Some("m23"));
    let delta_ids: Vec<&str> = delta.messages.iter().map(|m| m.id.as_str()).collect();
    assert_eq!(delta_ids, vec!["m24", "m25"]);

    // Streaming delta on m25 advances tab seq to 26 -> afterSeq=25 returns just m25.
    assert_eq!(
        store.append_message_delta(&tab_id, "m25", Some(" +tail"), None, 99),
        Some(26)
    );
    let tail_delta = store.get_messages_page(&tab_id, Some(25), None, Some(20));
    assert!(tail_delta.incremental);
    assert_eq!(tail_delta.prev_message_id.as_deref(), Some("m24"));
    assert_eq!(tail_delta.messages.len(), 1);
    assert_eq!(tail_delta.messages[0].id, "m25");
    assert_eq!(tail_delta.messages[0].text, "msg 25 +tail");

    // Out-of-range afterSeq (from the future) or too many changes falls back to latest page.
    let fallback = store.get_messages_page(&tab_id, Some(999), None, Some(5));
    assert!(!fallback.incremental);
    assert!(fallback.has_more);
    assert_eq!(fallback.messages.len(), 5);
    assert_eq!(fallback.messages.first().unwrap().id, "m21");

    let overflow_fallback = store.get_messages_page(&tab_id, Some(0), None, Some(5));
    assert!(!overflow_fallback.incremental);
    assert!(overflow_fallback.has_more);
    assert_eq!(overflow_fallback.messages.len(), 5);
    assert_eq!(overflow_fallback.messages.first().unwrap().id, "m21");
}

#[test]
fn get_tool_call_returns_full_details_while_wire_summary_strips_them() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    let mut msg = sample_msg("m1", "ran command");
    msg.tool_calls.push(ToolCallItem {
        id: "tc_big".to_string(),
        name: "Bash".to_string(),
        input_summary: String::new(),
        input_json: Some(r#"{"command":"cargo test --workspace"}"#.to_string()),
        output: Some("test result: ok. 120 passed".to_string()),
        status: ToolCallStatus::Done,
        duration_ms: Some(420),
        has_details: false,
    });
    store.add_message(&tab_id, msg.clone());

    let summary = msg.to_wire_summary();
    let tc_summary = &summary.tool_calls[0];
    assert!(tc_summary.has_details);
    assert!(tc_summary.input_json.is_none());
    assert!(tc_summary.output.is_none());
    assert_eq!(tc_summary.input_summary, "cargo test --workspace");

    let full = store.get_tool_call(&tab_id, "m1", "tc_big").unwrap();
    assert!(full.has_details);
    assert_eq!(
        full.input_json.as_deref(),
        Some(r#"{"command":"cargo test --workspace"}"#)
    );
    assert_eq!(full.output.as_deref(), Some("test result: ok. 120 passed"));
    assert!(store.get_tool_call(&tab_id, "m1", "tc_missing").is_none());
}

#[test]
fn streaming_deltas_and_tool_upserts_defer_past_structural_debounce_and_flush_on_demand() {
    let home = TestHome::new();
    let written = Arc::new(Mutex::new(Vec::<PathBuf>::new()));
    let written_cb = Arc::clone(&written);
    let store = StateStore::open_hooks(home.files(), move |op, path, bytes, mode| {
        real_io(op, path, bytes, mode)?;
        written_cb.lock().unwrap().push(path.to_owned());
        Ok(())
    });

    let tab_a = create_tab(&store);
    let tab_b = create_tab(&store);
    let mut streaming_msg = sample_msg("m_stream", "");
    streaming_msg.status = MessageStatus::Streaming;
    store.add_message(&tab_a, streaming_msg);
    store.save_now().unwrap();
    written.lock().unwrap().clear();

    let tab_a_msgs_path = home.files().messages_path(&tab_a).unwrap();
    let tab_b_msgs_path = home.files().messages_path(&tab_b).unwrap();
    let index_path = home.files().index_path();

    // Streaming deltas and in-place tool upserts on Tab A use STREAMING_SAVE_DEBOUNCE (3s),
    // while structural writes on Tab B and status updates on Tab A still flush at SAVE_DEBOUNCE (250ms).
    assert!(store
        .append_message_delta(&tab_a, "m_stream", Some("hello "), Some("think "), 10)
        .is_some());
    assert!(store
        .upsert_tool_call(
            &tab_a,
            "m_stream",
            ToolCallItem {
                id: "tc_1".to_string(),
                name: "Bash".to_string(),
                input_summary: "ls".to_string(),
                input_json: Some(r#"{"command":"ls"}"#.to_string()),
                output: None,
                status: ToolCallStatus::Running,
                duration_ms: None,
                has_details: false,
            },
            11,
        )
        .is_some());
    let _ = store.update_tab(
        &tab_a,
        TabPatch {
            status_detail: Some(Some("Running Bash".to_string())),
            ..Default::default()
        },
    );
    store.add_message(&tab_b, sample_msg("mb1", "structural message"));

    // Wait past SAVE_DEBOUNCE (250ms) so structural writes flush, while staying well under 3s.
    let deadline = Instant::now() + Duration::from_secs(2);
    loop {
        let log = written.lock().unwrap();
        if log.contains(&tab_b_msgs_path) && log.contains(&index_path) {
            break;
        }
        drop(log);
        assert!(
            Instant::now() < deadline,
            "structural writes did not flush within timeout"
        );
        std::thread::sleep(Duration::from_millis(25));
    }
    std::thread::sleep(Duration::from_millis(150));

    {
        let log = written.lock().unwrap();
        assert!(
            !log.contains(&tab_a_msgs_path),
            "streaming tab's messages.jsonl must not be flushed early by 250ms structural saves: {log:?}"
        );
    }

    // Immediate turn-end flush persists Tab A's streamed text, thinking, and tool call.
    assert!(store
        .append_message_delta(&tab_a, "m_stream", Some("world"), Some("more"), 12)
        .is_some());
    store.save_now().unwrap();
    assert!(written.lock().unwrap().contains(&tab_a_msgs_path));

    let reopened = StateStore::open(home.files());
    let reloaded = reopened.get_messages(&tab_a);
    assert_eq!(reloaded.len(), 1);
    assert_eq!(reloaded[0].text, "hello world");
    assert_eq!(reloaded[0].thinking.as_deref(), Some("think more"));
    assert_eq!(reloaded[0].tool_calls.len(), 1);
    assert_eq!(reloaded[0].tool_calls[0].id, "tc_1");
    assert_eq!(
        reloaded[0].segments,
        vec![
            MessageSegment::text("hello "),
            MessageSegment::tool("tc_1"),
            MessageSegment::text("world"),
        ]
    );
}

#[test]
fn upsert_tool_call_mutates_in_place_updates_existing_and_reloads_cleanly() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    let mut msg = sample_msg("m1", "initial text");
    msg.thinking = Some("initial thought".to_string());
    msg.segments = vec![MessageSegment::text("initial text")];
    store.add_message(&tab_id, msg);

    let running = ToolCallItem {
        id: "tc_a".to_string(),
        name: "Read".to_string(),
        input_summary: "Cargo.toml".to_string(),
        input_json: Some(r#"{"path":"Cargo.toml"}"#.to_string()),
        output: None,
        status: ToolCallStatus::Running,
        duration_ms: None,
        has_details: false,
    };
    assert!(store
        .upsert_tool_call("missing_tab", "m1", running.clone(), 10)
        .is_none());
    assert!(store
        .upsert_tool_call(&tab_id, "missing_msg", running.clone(), 10)
        .is_none());
    assert!(store.upsert_tool_call(&tab_id, "m1", running, 10).is_some());

    let done = ToolCallItem {
        id: "tc_a".to_string(),
        name: "Read".to_string(),
        input_summary: "Cargo.toml".to_string(),
        input_json: Some(r#"{"path":"Cargo.toml"}"#.to_string()),
        output: Some("[package]\nname = \"agentsterm-daemon\"".to_string()),
        status: ToolCallStatus::Done,
        duration_ms: Some(15),
        has_details: false,
    };
    assert!(store.upsert_tool_call(&tab_id, "m1", done, 25).is_some());

    let current = store.get_messages(&tab_id);
    assert_eq!(current.len(), 1);
    assert_eq!(current[0].text, "initial text");
    assert_eq!(current[0].thinking.as_deref(), Some("initial thought"));
    assert_eq!(current[0].updated_at, 25);
    assert_eq!(current[0].tool_calls.len(), 1);
    assert_eq!(current[0].tool_calls[0].status, ToolCallStatus::Done);
    assert_eq!(
        current[0].tool_calls[0].output.as_deref(),
        Some("[package]\nname = \"agentsterm-daemon\"")
    );
    assert_eq!(
        current[0].segments,
        vec![
            MessageSegment::text("initial text"),
            MessageSegment::tool("tc_a"),
        ]
    );

    store.save_now().unwrap();
    let reopened = StateStore::open(home.files());
    assert_eq!(reopened.get_messages(&tab_id), current);
}

#[test]
fn streaming_mutation_during_in_flight_write_defers_next_checkpoint_instead_of_spinning() {
    let home = TestHome::new();
    let pause = Arc::new(AtomicBool::new(false));
    let pause_writer = pause.clone();
    let msg_writes = Arc::new(AtomicUsize::new(0));
    let msg_writes_cb = msg_writes.clone();
    let (started, writing) = mpsc::channel();
    let (release, resume) = mpsc::channel();
    let store = StateStore::open_hooks(home.files(), move |op, path, bytes, mode| {
        if path.ends_with("messages.jsonl") {
            msg_writes_cb.fetch_add(1, Ordering::SeqCst);
            if pause_writer.swap(false, Ordering::SeqCst) {
                started.send(()).unwrap();
                resume.recv_timeout(TIMEOUT).unwrap();
            }
        }
        real_io(op, path, bytes, mode)
    });

    let tab_id = create_tab(&store);
    let mut msg = sample_msg("m1", "seed ");
    msg.status = MessageStatus::Streaming;
    store.add_message(&tab_id, msg);
    store.save_now().unwrap();
    msg_writes.store(0, Ordering::SeqCst);

    // Pause an in-flight structural save, then apply a streaming delta while it is writing.
    pause.store(true, Ordering::SeqCst);
    store.add_message(&tab_id, sample_msg("m2", "trigger"));
    writing.recv_timeout(TIMEOUT).unwrap();
    assert!(store
        .append_message_delta(&tab_id, "m1", Some("mid-write"), None, 99)
        .is_some());
    release.send(()).unwrap();

    // Wait past SAVE_DEBOUNCE (250ms); the streaming delta must defer to STREAMING_SAVE_DEBOUNCE
    // rather than immediately spinning a second write right after the first completes.
    std::thread::sleep(Duration::from_millis(400));
    assert_eq!(
        msg_writes.load(Ordering::SeqCst),
        1,
        "streaming delta arriving during an in-flight write should defer to the next streaming checkpoint"
    );

    // Explicit flush still persists the mid-write delta cleanly.
    store.save_now().unwrap();
    let reopened = StateStore::open(home.files());
    assert_eq!(reopened.get_messages(&tab_id)[0].text, "seed mid-write");
}

#[tokio::test]
async fn open_tab_count_and_validate_working_dir_async_match_contracts() {
    let home = TestHome::new();
    fs::create_dir_all(&home.0).unwrap();
    let store = StateStore::open(home.files());
    assert_eq!(store.open_tab_count(), 0);

    let dir_str = home.0.to_string_lossy().into_owned();
    let t1 = store
        .create_tab_async("claude", None, Some(&dir_str), None, None, None, None)
        .await
        .expect("create_tab_async with valid dir");
    let t2 = store
        .create_tab_async(
            "shell",
            None,
            Some(&dir_str),
            None,
            None,
            None,
            Some(ShellMode::Pty),
        )
        .await
        .expect("create_tab_async pty");
    assert_eq!(store.open_tab_count(), 2);
    assert_eq!(store.open_tab_count(), store.list_tabs().tabs.len());

    // Closing a tab reduces open_tab_count while moving it to closed_tabs.
    let _ = store.delete_tab(&t1.id);
    assert_eq!(store.open_tab_count(), 1);
    assert_eq!(store.list_closed_tabs().len(), 1);

    // Reviving restores open_tab_count.
    let _ = store.revive_tab(&t1.id).expect("revive tab");
    assert_eq!(store.open_tab_count(), 2);
    let _ = store.delete_tab(&t2.id);
    assert_eq!(store.open_tab_count(), 1);

    // validate_working_dir_async accepts dirs and rejects missing paths and regular files.
    assert!(validate_working_dir_async(dir_str).await.is_ok());
    let missing = home.0.join("does-not-exist").to_string_lossy().into_owned();
    assert!(validate_working_dir_async(missing).await.is_err());
    let file = home.0.join("regular-file");
    fs::write(&file, b"x").unwrap();
    assert!(
        validate_working_dir_async(file.to_string_lossy().into_owned())
            .await
            .is_err()
    );
}

#[test]
fn tab_pinned_persists_across_reload_and_clears_on_close_revive() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    assert!(!store.get_tab(&tab_id).unwrap().pinned);

    let pinned = store
        .update_tab(
            &tab_id,
            TabPatch {
                pinned: Some(true),
                ..Default::default()
            },
        )
        .unwrap();
    assert!(pinned.pinned);

    // Partial update preserves pinned state.
    let renamed = store
        .update_tab(
            &tab_id,
            TabPatch {
                title: Some("Important Agent".to_string()),
                ..Default::default()
            },
        )
        .unwrap();
    assert!(renamed.pinned);
    assert_eq!(renamed.title, "Important Agent");

    store.save_now().unwrap();
    let reopened = StateStore::open(home.files());
    let reloaded = reopened.get_tab(&tab_id).unwrap();
    assert!(reloaded.pinned);
    assert_eq!(reloaded.title, "Important Agent");

    // Closing and reviving clears pinned so archived tabs return unpinned.
    assert!(reopened.delete_tab(&tab_id).is_some());
    let revived = reopened.revive_tab(&tab_id).unwrap();
    assert!(!revived.pinned);
}

#[test]
fn mutation_dedup_rebuilds_across_restart_and_evicts_bounded_ring() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);

    let mut u1 = sample_msg("u1", "hello");
    u1.role = MessageRole::User;
    u1.client_mutation_id = Some("mut-turn-1".to_string());
    u1.merged_client_mutation_ids = vec!["mut-turn-merged-2".to_string()];
    let a1 = sample_msg("a1", "world");
    store.add_message(&tab_id, u1.clone());
    store.add_message(&tab_id, a1.clone());
    store.record_turn_mutations(
        &tab_id,
        &["mut-turn-1".to_string(), "mut-turn-merged-2".to_string()],
        &u1.id,
        &a1.id,
    );

    let (_, q1) = store
        .enqueue_message(
            &tab_id,
            "queued prompt",
            None,
            &[],
            &[],
            None,
            Some("mut-q-1"),
        )
        .unwrap();
    assert_eq!(q1.client_mutation_id.as_deref(), Some("mut-q-1"));

    store.save_now().unwrap();

    // Reload from disk (simulating daemon restart) and verify dedup table is rebuilt,
    // including additional merged mutation IDs from combined queued prompts.
    let reopened = StateStore::open(home.files());
    for expected_mut in ["mut-turn-1", "mut-turn-merged-2"] {
        match reopened.resolve_mutation_send_response(&tab_id, expected_mut) {
            Some(crate::protocol::SendMessageResponse::Immediate {
                user_message,
                assistant_message,
            }) => {
                assert_eq!(user_message.id, "u1");
                assert_eq!(assistant_message.id, "a1");
                assert_eq!(
                    user_message.client_mutation_id.as_deref(),
                    Some("mut-turn-1")
                );
                assert_eq!(
                    user_message.merged_client_mutation_ids,
                    vec!["mut-turn-merged-2"]
                );
            }
            other => panic!("expected rebuilt Immediate outcome for {expected_mut}, got {other:?}"),
        }
    }
    match reopened.resolve_mutation_send_response(&tab_id, "mut-q-1") {
        Some(crate::protocol::SendMessageResponse::Queued {
            queued: true,
            queued_message,
            ..
        }) => {
            assert_eq!(queued_message.id, q1.id);
            assert_eq!(
                queued_message.client_mutation_id.as_deref(),
                Some("mut-q-1")
            );
        }
        other => panic!("expected rebuilt Queued outcome, got {other:?}"),
    }

    // Bounded FIFO eviction at MAX_MUTATIONS_PER_TAB (128).
    let tab2 = create_tab(&reopened);
    for i in 0..(MAX_MUTATIONS_PER_TAB + 25) {
        reopened.record_turn_mutations(&tab2, &[format!("mut-{i}")], "u1", "a1");
    }
    assert_eq!(reopened.mutation_dedup_len(&tab2), MAX_MUTATIONS_PER_TAB);
    assert!(reopened.lookup_mutation(&tab2, "mut-0").is_none());
    assert!(reopened.lookup_mutation(&tab2, "mut-24").is_none());
    assert!(reopened.lookup_mutation(&tab2, "mut-25").is_some());
    assert!(reopened
        .lookup_mutation(&tab2, &format!("mut-{}", MAX_MUTATIONS_PER_TAB + 24))
        .is_some());
}

#[test]
fn startup_load_sanitizes_legacy_assistant_tags_and_previews_without_rewriting_clean_store() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());

    let legacy_tab = store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let token_only_preview_tab = store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let shell_tab = store
        .create_tab("shell", None, None, None, None, None, None)
        .unwrap();

    // User message mentioning prompt tags must stay untouched and still backfill task_summary.
    let mut user_msg = sample_msg(
        "u1",
        "Fix crash and inspect <this-work-is-done-172728> handling",
    );
    user_msg.role = MessageRole::User;
    store.add_message(&legacy_tab.id, user_msg.clone());

    let mut legacy_assistant = sample_msg(
        "a1",
        "<tab_task_summary>Fix crash</tab_task_summary>\nChecked logs.\n\nShipped!\n\n<this-work-is-done-172728>",
    );
    legacy_assistant.segments = vec![
        MessageSegment::text("<tab_task_summary>Fix crash</tab_task_summary>\nChecked logs."),
        MessageSegment::tool("tc1"),
        MessageSegment::text(
            "The `<tab_task_summary>x</tab_task_summary>` tag stayed.\n\nShipped!\n\n<this-work-is-done-172728>",
        ),
    ];
    store.add_message(&legacy_tab.id, legacy_assistant);

    let mut tag_only_assistant = sample_msg(
        "a2",
        "<tab_task_summary>Retry</tab_task_summary>\n<this-work-is-done-172728>",
    );
    tag_only_assistant.segments = vec![
        MessageSegment::text("<tab_task_summary>Retry</tab_task_summary>"),
        MessageSegment::tool("tc2"),
        MessageSegment::text("<this-work-is-done-172728>"),
    ];
    store.add_message(&legacy_tab.id, tag_only_assistant);

    let quoted_code =
        "```rust\nconst T: &str = \"<this-work-is-done-172728>\";\n```\nStill working.";
    let mut quoted_assistant = sample_msg("a3", quoted_code);
    quoted_assistant.segments = vec![MessageSegment::text(quoted_code)];
    store.add_message(&legacy_tab.id, quoted_assistant);

    store.update_tab(
        &legacy_tab.id,
        TabPatch {
            last_message_preview: Some(Some(
                "<tab_task_summary>Fix crash</tab_task_summary> Shipped!\n<this-work-is-done-172728>"
                    .to_string(),
            )),
            ..Default::default()
        },
    );
    store.update_tab(
        &token_only_preview_tab.id,
        TabPatch {
            task_summary: Some(Some("Existing summary".to_string())),
            last_message_preview: Some(Some("<this-work-is-done-172728>".to_string())),
            ..Default::default()
        },
    );

    // Shell tab output and preview must never be stripped.
    let mut shell_msg = sample_msg("s1", "<this-work-is-done-172728>");
    shell_msg.segments = vec![MessageSegment::text("<this-work-is-done-172728>")];
    store.add_message(&shell_tab.id, shell_msg.clone());
    store.update_tab(
        &shell_tab.id,
        TabPatch {
            task_summary: Some(Some("Shell task".to_string())),
            last_message_preview: Some(Some("<this-work-is-done-172728>".to_string())),
            ..Default::default()
        },
    );
    store.save_now().unwrap();

    // First reopen sanitizes legacy persisted messages + previews and persists the cleaned state.
    let writes_on_migration = Arc::new(Mutex::new(Vec::<PathBuf>::new()));
    let w_mig = Arc::clone(&writes_on_migration);
    let migrated = StateStore::open_hooks(home.files(), move |op, path, bytes, mode| {
        w_mig.lock().unwrap().push(path.to_owned());
        real_io(op, path, bytes, mode)
    });

    let loaded_legacy = migrated.get_tab(&legacy_tab.id).unwrap();
    assert_eq!(
        loaded_legacy.last_message_preview.as_deref(),
        Some("Shipped!")
    );
    assert_eq!(
        loaded_legacy.task_summary.as_deref(),
        Some("Fix crash and inspect <this-work-is-done-172728> handling")
    );
    assert_eq!(
        migrated
            .get_tab(&token_only_preview_tab.id)
            .unwrap()
            .last_message_preview,
        None
    );

    let msgs = migrated.get_messages(&legacy_tab.id);
    assert_eq!(msgs[0].text, user_msg.text);
    assert_eq!(msgs[1].text, "Checked logs.\n\nShipped!");
    assert_eq!(
        msgs[1].segments,
        vec![
            MessageSegment::text("Checked logs."),
            MessageSegment::tool("tc1"),
            MessageSegment::text(
                "The `<tab_task_summary>x</tab_task_summary>` tag stayed.\n\nShipped!",
            ),
        ]
    );
    assert_eq!(msgs[2].text, "");
    assert_eq!(msgs[2].segments, vec![MessageSegment::tool("tc2")]);
    assert_eq!(msgs[3].text, quoted_code);
    assert_eq!(msgs[3].segments, vec![MessageSegment::text(quoted_code)]);

    // Shell tab remained untouched.
    assert_eq!(
        migrated.get_messages(&shell_tab.id)[0].text,
        "<this-work-is-done-172728>"
    );
    assert_eq!(
        migrated
            .get_tab(&shell_tab.id)
            .unwrap()
            .last_message_preview
            .as_deref(),
        Some("<this-work-is-done-172728>")
    );

    let mig_paths = writes_on_migration.lock().unwrap();
    assert!(mig_paths.contains(&home.files().index_path()));
    assert!(mig_paths.contains(&home.files().messages_path(&legacy_tab.id).unwrap()));
    assert!(!mig_paths.contains(&home.files().messages_path(&shell_tab.id).unwrap()));
    drop(mig_paths);
    drop(migrated);

    // Second reopen sees already-clean data and performs zero disk rewrites.
    let writes_on_clean = Arc::new(Mutex::new(Vec::<PathBuf>::new()));
    let w_clean = Arc::clone(&writes_on_clean);
    let _clean = StateStore::open_hooks(home.files(), move |op, path, bytes, mode| {
        w_clean.lock().unwrap().push(path.to_owned());
        real_io(op, path, bytes, mode)
    });
    assert!(
        writes_on_clean.lock().unwrap().is_empty(),
        "clean reopen should not mark index or messages dirty"
    );
}

#[test]
fn append_only_saves_write_only_dirty_messages_and_compact_on_thresholds() {
    let home = TestHome::new();
    let events = Arc::new(Mutex::new(Vec::<(WriteOp, usize)>::new()));
    let ev_cb = Arc::clone(&events);
    let store = StateStore::open_hooks(home.files(), move |op, path, bytes, mode| {
        real_io(op, path, bytes, mode)?;
        if path.ends_with("messages.jsonl") {
            ev_cb.lock().unwrap().push((op, bytes.len()));
        }
        Ok(())
    });

    let tab_id = create_tab(&store);
    for i in 0..20 {
        store.add_message(&tab_id, sample_msg(&format!("h_{i}"), &"x".repeat(4096)));
    }
    let mut active = sample_msg("active", "seed");
    active.status = MessageStatus::Streaming;
    store.add_message(&tab_id, active);
    store.save_now().unwrap();

    let mpath = home.files().messages_path(&tab_id).unwrap();
    let seed_size = fs::metadata(&mpath).unwrap().len() as usize;
    let seed_ino = fs::metadata(&mpath).unwrap().ino();
    assert!(seed_size > 80 * 1024);

    // 15 streaming checkpoints must be tiny in-place appends (same inode, <2 KiB per save).
    events.lock().unwrap().clear();
    for i in 1..=15 {
        store.append_message_delta(&tab_id, "active", Some(" delta"), None, i);
        store.save_now().unwrap();
    }
    {
        let log = events.lock().unwrap();
        assert_eq!(log.len(), 15);
        for (op, bytes) in log.iter() {
            assert_eq!(*op, WriteOp::Append);
            assert!(
                *bytes < 4096,
                "append should write only dirty active message, got {bytes} B"
            );
        }
    }
    assert_eq!(
        fs::metadata(&mpath).unwrap().ino(),
        seed_ino,
        "append-only writes must keep the same inode"
    );

    // 16th update crosses dead_records >= 16 -> triggers atomic compaction (new inode, shrinks file).
    let pre_compact_size = fs::metadata(&mpath).unwrap().len();
    events.lock().unwrap().clear();
    store.append_message_delta(&tab_id, "active", Some(" compact"), None, 16);
    store.save_now().unwrap();
    {
        let log = events.lock().unwrap();
        assert_eq!(log.len(), 1);
        assert_eq!(log[0].0, WriteOp::Atomic);
    }
    let post_compact_size = fs::metadata(&mpath).unwrap().len();
    assert!(
        post_compact_size < pre_compact_size,
        "compaction should reclaim superseded lines ({post_compact_size} < {pre_compact_size})"
    );

    // Reload verifies exact history + updated active message in original order.
    let expected = store.get_messages(&tab_id);
    drop(store);
    let reopened = StateStore::open(home.files());
    let reloaded = reopened.get_messages(&tab_id);
    assert_eq!(reloaded.len(), 21);
    assert_eq!(reloaded[0].id, "h_0");
    assert_eq!(reloaded[20].id, "active");
    assert_eq!(reloaded[20].text, expected[20].text);

    // Byte-ratio compaction threshold: single 70 KiB message updated once triggers compaction
    // because dead_bytes >= 64 KiB and projected log_bytes >= 2 * live_bytes.
    let big_tab = create_tab(&reopened);
    reopened.add_message(&big_tab, sample_msg("big", &"B".repeat(70 * 1024)));
    reopened.save_now().unwrap();
    let big_path = home.files().messages_path(&big_tab).unwrap();
    let big_len_before = fs::metadata(&big_path).unwrap().len();
    reopened.append_message_delta(&big_tab, "big", Some("!"), None, 2);
    reopened.save_now().unwrap();
    let big_len_after = fs::metadata(&big_path).unwrap().len();
    assert!(
        big_len_after < big_len_before + 1024,
        "byte-ratio threshold should compact single 70 KiB message instead of doubling file ({big_len_before} -> {big_len_after})"
    );
}

#[test]
fn upsert_by_id_preserves_first_seen_order_across_appends_and_reload() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    store.add_message(&tab_id, sample_msg("m1", "first"));
    store.add_message(&tab_id, sample_msg("m2", "second"));
    store.add_message(&tab_id, sample_msg("m3", "third"));
    store.save_now().unwrap();

    // Mutate m1 so its updated record is appended after m3 in messages.jsonl.
    store.append_message_delta(&tab_id, "m1", Some(" updated"), None, 50);
    store.save_now().unwrap();

    let raw = fs::read_to_string(home.files().messages_path(&tab_id).unwrap()).unwrap();
    assert_eq!(
        raw.lines().count(),
        4,
        "expected 3 initial + 1 appended line"
    );

    drop(store);
    let reopened = StateStore::open(home.files());
    let msgs = reopened.get_messages(&tab_id);
    assert_eq!(
        msgs.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(),
        vec!["m1", "m2", "m3"]
    );
    assert_eq!(msgs[0].text, "first updated");
}

#[test]
fn lock_partitioning_streaming_ops_never_block_on_workspace_index_and_tabs_run_concurrently() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_a = create_tab(&store);
    let tab_b = create_tab(&store);
    store.add_message(&tab_a, sample_msg("ma", ""));
    store.add_message(&tab_b, sample_msg("mb", ""));

    // Proof 1: Holding WorkspaceIndex lock must NOT block hot streaming ops on any tab.
    {
        let _idx_guard = lock_or_recover(&store.index);
        let store_bg = store.clone();
        let tab_a_bg = tab_a.clone();
        let handle = std::thread::spawn(move || {
            let s1 = store_bg
                .append_message_delta(&tab_a_bg, "ma", Some("nonblocking"), None, 10)
                .expect("append_message_delta must succeed while WorkspaceIndex is locked");
            let s2 = store_bg
                .upsert_tool_call(
                    &tab_a_bg,
                    "ma",
                    ToolCallItem {
                        id: "tc_nb".to_string(),
                        name: "Bash".to_string(),
                        input_summary: "echo ok".to_string(),
                        input_json: None,
                        output: None,
                        status: ToolCallStatus::Running,
                        duration_ms: None,
                        has_details: false,
                    },
                    11,
                )
                .expect("upsert_tool_call must succeed while WorkspaceIndex is locked");
            (s1, s2)
        });
        let (s1, s2) = handle.join().expect("streaming thread must not deadlock");
        assert!(s2 > s1);
    }

    // Proof 2: Concurrent streaming on Tab A + Tab B + concurrent metadata reads/writes + saves.
    let stop = Arc::new(AtomicBool::new(false));
    let reader_stop = Arc::clone(&stop);
    let reader_store = store.clone();
    let tab_a_r = tab_a.clone();
    let tab_b_r = tab_b.clone();
    let reader = std::thread::spawn(move || {
        let mut prev_a = 0u64;
        let mut prev_b = 0u64;
        while !reader_stop.load(Ordering::Relaxed) {
            let ta = reader_store.get_tab(&tab_a_r).unwrap();
            let tb = reader_store.get_tab(&tab_b_r).unwrap();
            assert!(ta.seq >= prev_a, "tab_a seq regressed");
            assert!(tb.seq >= prev_b, "tab_b seq regressed");
            prev_a = ta.seq;
            prev_b = tb.seq;
            let _ = reader_store.set_tab_status_detail(&tab_a_r, Some(format!("seq {prev_a}")));
            let _ = reader_store.list_tabs();
            let snap = reader_store
                .get_tab_messages_page(&tab_b_r, None, None, Some(5))
                .unwrap();
            assert_eq!(snap.tab.seq, snap.seq);
        }
    });

    let s_a = store.clone();
    let t_a = tab_a.clone();
    let writer_a = std::thread::spawn(move || {
        for i in 0..100 {
            s_a.append_message_delta(&t_a, "ma", Some("a"), None, i);
        }
    });
    let s_b = store.clone();
    let t_b = tab_b.clone();
    let writer_b = std::thread::spawn(move || {
        for i in 0..100 {
            s_b.append_message_delta(&t_b, "mb", Some("b"), None, i);
            if i % 25 == 0 {
                s_b.save_now().unwrap();
            }
        }
    });

    writer_a.join().unwrap();
    writer_b.join().unwrap();
    stop.store(true, Ordering::Relaxed);
    reader.join().unwrap();

    store.save_now().unwrap();
    drop(store);
    let reopened = StateStore::open(home.files());
    assert_eq!(
        reopened.get_messages(&tab_a)[0].text,
        format!("nonblocking{}", "a".repeat(100))
    );
    assert_eq!(reopened.get_messages(&tab_b)[0].text, "b".repeat(100));
}

#[test]
fn dropping_store_joins_writer_thread_so_deleted_temp_dir_is_never_resurrected() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    store.add_message(&tab_id, sample_msg("m1", "pending debounced write"));
    // Drop without calling `save_now()`: `StoreWriter::drop` must flush and join the
    // background writer thread before returning.
    drop(store);
    fs::remove_dir_all(&home.0).unwrap();
    // Wait past SAVE_DEBOUNCE to prove no detached writer recreates the directory.
    std::thread::sleep(Duration::from_millis(350));
    assert!(
        !home.0.exists(),
        "detached store-writer recreated deleted directory {}",
        home.0.display()
    );
}

#[tokio::test]
async fn dropping_store_inside_tokio_runtime_aborts_prune_loop_and_joins_writer() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());
    let tab_id = create_tab(&store);
    store.add_message(&tab_id, sample_msg("m1", "pending debounced write"));
    store.flush_nonblocking();
    // Previously `prune_loop` and `flush_nonblocking` held strong `StateStore` clones
    // until runtime/blocking-task completion, keeping `store-writer` alive past `drop(store)`.
    drop(store);
    fs::remove_dir_all(&home.0).unwrap();
    tokio::time::sleep(Duration::from_millis(350)).await;
    assert!(
        !home.0.exists(),
        "store-writer recreated deleted directory {} inside tokio runtime",
        home.0.display()
    );
}

#[test]
fn truncate_messages_from_validates_rewrites_disk_and_forces_full_sync() {
    let home = TestHome::new();
    let store = StateStore::open(home.files());

    let shell_id = create_tab(&store);
    let mut shell_u1 = sample_msg("su1", "ls");
    shell_u1.role = MessageRole::User;
    store.add_message(&shell_id, shell_u1);
    assert_eq!(
        store.truncate_messages_from(&shell_id, "su1", None).err(),
        Some(TruncateMessagesError::ShellNotSupported)
    );

    let tab = store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();

    let mut u1 = sample_msg("u1", "First question");
    u1.role = MessageRole::User;
    let mut a1 = sample_msg("a1", "First answer");
    a1.pinned = true;
    a1.pinned_at = Some(100);
    let mut u2 = sample_msg("u2", "Second question");
    u2.role = MessageRole::User;
    let mut a2 = sample_msg("a2", "Second answer");
    a2.pinned = true;
    a2.pinned_at = Some(200);

    store.add_message(&tab_id, u1);
    store.add_message(&tab_id, a1);
    store.add_message(&tab_id, u2);
    let seq_before = store.add_message(&tab_id, a2).unwrap();
    store
        .update_tab(
            &tab_id,
            TabPatch {
                session_ref: Some(Some(crate::protocol::AgentSessionRef {
                    kind: "claude".to_string(),
                    value: "sess-123".to_string(),
                })),
                task_summary: Some(Some("Original summary".to_string())),
                ..Default::default()
            },
        )
        .unwrap();
    store
        .enqueue_message(&tab_id, "queued follow-up", None, &[], &[], None, None)
        .unwrap();
    store.save_now().unwrap();

    // Validation errors must not mutate the tab.
    assert_eq!(
        store.truncate_messages_from(&tab_id, "a2", None).err(),
        Some(TruncateMessagesError::NotUserMessage)
    );
    assert_eq!(
        store.truncate_messages_from(&tab_id, "missing", None).err(),
        Some(TruncateMessagesError::MessageNotFound)
    );
    assert_eq!(
        store
            .truncate_messages_from(&tab_id, "u2", Some("a2"))
            .err(),
        Some(TruncateMessagesError::InvalidReplyTarget)
    );
    assert_eq!(store.get_messages(&tab_id).len(), 4);

    // Mid-conversation truncation keeps [u1, a1], resets session/queue, preserves task_summary,
    // filters pinned summaries, and forces full sync for clients older than `trunc.seq`.
    let trunc = store
        .truncate_messages_from(&tab_id, "u2", Some("a1"))
        .expect("truncate from u2");
    assert_eq!(trunc.remaining_count, 2);
    assert_eq!(
        trunc
            .remaining_messages
            .iter()
            .map(|m| m.id.as_str())
            .collect::<Vec<_>>(),
        vec!["u1", "a1"]
    );
    assert_eq!(
        trunc
            .pinned_messages
            .iter()
            .map(|p| p.id.as_str())
            .collect::<Vec<_>>(),
        vec!["a1"]
    );
    assert_eq!(
        trunc.reply_to.as_ref().map(|r| r.message_id.as_str()),
        Some("a1")
    );
    assert!(trunc.tab.session_ref.is_none());
    assert!(trunc.tab.queued_messages.is_empty());
    assert_eq!(trunc.tab.task_summary.as_deref(), Some("Original summary"));
    assert!(trunc.seq > seq_before);

    let stale_page = store.get_messages_page(&tab_id, Some(seq_before), None, Some(20));
    assert!(
        !stale_page.incremental,
        "clients behind truncation must get full sync"
    );
    assert_eq!(stale_page.total_count, 2);

    let current_page = store.get_messages_page(&tab_id, Some(trunc.seq), None, Some(20));
    assert!(current_page.incremental);
    assert!(current_page.messages.is_empty());

    // Flush and reopen from disk: truncated messages must never resurrect.
    store.save_now().unwrap();
    drop(store);

    let reloaded = StateStore::open(home.files());
    let reloaded_ids: Vec<String> = reloaded
        .get_messages(&tab_id)
        .into_iter()
        .map(|m| m.id)
        .collect();
    assert_eq!(reloaded_ids, vec!["u1", "a1"]);
    assert!(reloaded.get_tab(&tab_id).unwrap().session_ref.is_none());

    // Truncating from the first user message also clears task_summary and empties disk history.
    let trunc_first = reloaded
        .truncate_messages_from(&tab_id, "u1", None)
        .expect("truncate from u1");
    assert_eq!(trunc_first.remaining_count, 0);
    assert!(trunc_first.tab.task_summary.is_none());
    reloaded.save_now().unwrap();
    drop(reloaded);

    let reloaded_empty = StateStore::open(home.files());
    assert!(reloaded_empty.get_messages(&tab_id).is_empty());
}
