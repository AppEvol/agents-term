//! Property-based tests that check random store operations against a simple model.

use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::PathBuf;

use proptest::prelude::*;

use super::throughput::Throughput;
use super::*;
use crate::protocol::{
    HtmlArtifact, MessageRole, MessageSegment, MessageSkillInput, MessageStatus, PermissionMode,
    TabPatch, ToolCallItem, ToolCallStatus,
};

const THROUGHPUT_WINDOW_MS: i64 = 2 * 60 * 60 * 1000;
const THROUGHPUT_RETENTION_MS: i64 = 48 * 60 * 60 * 1000;

fn pbt_config(cases: u32) -> ProptestConfig {
    ProptestConfig {
        cases,
        failure_persistence: None,
        ..ProptestConfig::default()
    }
}

struct ScratchDir {
    root: PathBuf,
}

impl ScratchDir {
    fn new(tag: &str) -> Self {
        let root = std::env::temp_dir().join(format!("agentsterm-pbt-{tag}-{}", rand_hex(10)));
        fs::create_dir_all(&root).expect("create scratch dir");
        Self { root }
    }
}

impl Drop for ScratchDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}

#[derive(Clone, Debug)]
enum PageMode {
    Latest(Option<usize>),
    AfterIndex(usize, Option<usize>),
    AfterUnknown(Option<usize>),
    BeforeIndex(usize, Option<usize>),
    BeforeUnknown(Option<usize>),
}

#[derive(Clone, Debug)]
enum StoreAction {
    CreateTab(u8),
    UpdateTab {
        tab_idx: usize,
        status_idx: u8,
        unread: bool,
    },
    DeleteTab(usize),
    ReviveTab(usize),
    AddMessage {
        tab_idx: usize,
        streaming: bool,
        has_tool: bool,
    },
    AppendDelta {
        tab_idx: usize,
        text: Option<String>,
        thinking: Option<String>,
    },
    UpsertToolCall {
        tab_idx: usize,
        tool_num: u8,
        done: bool,
    },
    ReplaceLast {
        tab_idx: usize,
        finalize: bool,
    },
    SetMessagePinned {
        tab_idx: usize,
        msg_idx: usize,
        pinned: bool,
    },
    UpsertArtifact {
        tab_idx: usize,
        art_num: u8,
        ver: u8,
    },
    RefreshArtifact {
        tab_idx: usize,
        art_num: u8,
        ver: u8,
    },
    Enqueue {
        tab_idx: usize,
        text: String,
        override_idx: u8,
        with_skill: bool,
    },
    RemoveQueued {
        tab_idx: usize,
        q_idx: usize,
    },
    PopNextQueued(usize),
    PopAllQueued(usize),
    QueryPage {
        tab_idx: usize,
        mode: PageMode,
    },
    SaveAndReload,
}

fn arb_small_text() -> impl Strategy<Value = String> {
    prop::collection::vec(
        prop::sample::select(vec![
            "a",
            "b",
            " ",
            "\n",
            "\r\n",
            "hello",
            "日本語",
            "• ",
            "🚀",
        ]),
        0..6,
    )
    .prop_map(|parts| parts.concat())
}

fn arb_page_mode() -> impl Strategy<Value = PageMode> {
    let limit = prop_oneof![
        Just(None),
        Just(Some(0usize)),
        Just(Some(1usize)),
        Just(Some(3usize)),
        Just(Some(20usize)),
        Just(Some(250usize)),
    ];
    prop_oneof![
        limit.clone().prop_map(PageMode::Latest),
        (0usize..12, limit.clone()).prop_map(|(i, l)| PageMode::AfterIndex(i, l)),
        limit.clone().prop_map(PageMode::AfterUnknown),
        (0usize..12, limit.clone()).prop_map(|(i, l)| PageMode::BeforeIndex(i, l)),
        limit.prop_map(PageMode::BeforeUnknown),
    ]
}

fn arb_store_action() -> impl Strategy<Value = StoreAction> {
    prop_oneof![
        4 => (0u8..4).prop_map(StoreAction::CreateTab),
        2 => (0usize..12, 0u8..4, any::<bool>()).prop_map(|(tab_idx, status_idx, unread)| {
            StoreAction::UpdateTab {
                tab_idx,
                status_idx,
                unread,
            }
        }),
        2 => (0usize..12).prop_map(StoreAction::DeleteTab),
        2 => (0usize..12).prop_map(StoreAction::ReviveTab),
        5 => (0usize..12, any::<bool>(), any::<bool>()).prop_map(|(tab_idx, streaming, has_tool)| {
            StoreAction::AddMessage {
                tab_idx,
                streaming,
                has_tool,
            }
        }),
        4 => (
            0usize..12,
            prop::option::of(arb_small_text()),
            prop::option::of(arb_small_text()),
        )
            .prop_map(|(tab_idx, text, thinking)| StoreAction::AppendDelta {
                tab_idx,
                text,
                thinking,
            }),
        3 => (0usize..12, 0u8..4, any::<bool>()).prop_map(|(tab_idx, tool_num, done)| {
            StoreAction::UpsertToolCall {
                tab_idx,
                tool_num,
                done,
            }
        }),
        2 => (0usize..12, any::<bool>()).prop_map(|(tab_idx, finalize)| StoreAction::ReplaceLast {
            tab_idx,
            finalize,
        }),
        3 => (0usize..12, 0usize..12, any::<bool>()).prop_map(|(tab_idx, msg_idx, pinned)| {
            StoreAction::SetMessagePinned {
                tab_idx,
                msg_idx,
                pinned,
            }
        }),
        2 => (0usize..12, 0u8..4, 0u8..5).prop_map(|(tab_idx, art_num, ver)| {
            StoreAction::UpsertArtifact {
                tab_idx,
                art_num,
                ver,
            }
        }),
        1 => (0usize..12, 0u8..4, 0u8..5).prop_map(|(tab_idx, art_num, ver)| {
            StoreAction::RefreshArtifact {
                tab_idx,
                art_num,
                ver,
            }
        }),
        4 => (0usize..12, arb_small_text(), 0u8..4, any::<bool>()).prop_map(
            |(tab_idx, text, override_idx, with_skill)| StoreAction::Enqueue {
                tab_idx,
                text,
                override_idx,
                with_skill,
            },
        ),
        2 => (0usize..12, 0usize..8).prop_map(|(tab_idx, q_idx)| StoreAction::RemoveQueued {
            tab_idx,
            q_idx,
        }),
        2 => (0usize..12).prop_map(StoreAction::PopNextQueued),
        2 => (0usize..12).prop_map(StoreAction::PopAllQueued),
        4 => (0usize..12, arb_page_mode()).prop_map(|(tab_idx, mode)| StoreAction::QueryPage {
            tab_idx,
            mode,
        }),
        1 => Just(StoreAction::SaveAndReload),
    ]
}

fn make_message(id: String, tab_id: &str, streaming: bool, has_tool: bool, ts: i64) -> ChatMessage {
    let mut tool_calls = Vec::new();
    let mut segments = Vec::new();
    if has_tool {
        tool_calls.push(ToolCallItem {
            id: format!("tc_{id}"),
            name: "Bash".to_string(),
            input_summary: "ls".to_string(),
            input_json: None,
            output: None,
            status: ToolCallStatus::Running,
            duration_ms: None,
            has_details: false,
        });
        segments.push(MessageSegment::tool(format!("tc_{id}")));
    }
    ChatMessage {
        id: id.clone(),
        tab_id: tab_id.to_string(),
        role: if streaming {
            MessageRole::Assistant
        } else {
            MessageRole::User
        },
        text: if has_tool {
            String::new()
        } else {
            format!("msg_{id}")
        },
        thinking: None,
        tool_calls,
        segments,
        denied_actions: Vec::new(),
        permission_mode: None,
        status: if streaming {
            MessageStatus::Streaming
        } else {
            MessageStatus::Complete
        },
        error: None,
        usage: None,
        created_at: ts,
        updated_at: ts,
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

fn assert_store_invariants(store: &StateStore, model_msgs: &HashMap<String, Vec<ChatMessage>>) {
    let resp = store.list_tabs();
    assert!(resp.tabs.len() <= MAX_OPEN_TABS);
    assert!(resp.closed_tabs.len() <= MAX_CLOSED_TABS);

    let open_ids: HashSet<&str> = resp.tabs.iter().map(|t| t.id.as_str()).collect();
    let closed_ids: HashSet<&str> = resp.closed_tabs.iter().map(|t| t.id.as_str()).collect();
    assert_eq!(open_ids.len(), resp.tabs.len(), "duplicate open tab IDs");
    assert_eq!(
        closed_ids.len(),
        resp.closed_tabs.len(),
        "duplicate closed tab IDs"
    );
    assert!(
        open_ids.is_disjoint(&closed_ids),
        "open and closed tab IDs overlap"
    );

    match resp.active_tab_id.as_deref() {
        None => assert!(resp.tabs.is_empty(), "active_tab_id None while tabs exist"),
        Some(active) => assert!(
            open_ids.contains(active),
            "active_tab_id {active} not in open tabs"
        ),
    }

    let mut live_queued_ids: HashSet<String> = HashSet::new();
    for tab in &resp.tabs {
        assert!(tab.queued_messages.len() <= MAX_QUEUED_MESSAGES_PER_TAB);
        for q in &tab.queued_messages {
            live_queued_ids.insert(q.id.clone());
        }
        let msgs = store.get_messages(&tab.id);
        assert_eq!(tab.message_count, msgs.len(), "message_count mismatch");
        assert_eq!(
            tab.last_message_id.as_deref(),
            msgs.last().map(|m| m.id.as_str()),
            "last_message_id mismatch"
        );
        if let Some(expected) = model_msgs.get(&tab.id) {
            assert_eq!(
                msgs.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(),
                expected.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(),
                "message ID sequence diverged for tab {}",
                tab.id
            );
        }
        // Full backward pagination with page size 3 must reconstruct the exact message list.
        let mut collected: Vec<ChatMessage> = Vec::new();
        let mut page = store.get_messages_page(&tab.id, None, None, Some(3));
        assert_eq!(page.total_count, msgs.len());
        assert!(!page.incremental);
        collected.extend(page.messages.iter().cloned());
        let mut guard = 0usize;
        while page.has_more {
            guard += 1;
            assert!(guard <= msgs.len() + 2, "pagination failed to terminate");
            let oldest_id = collected.first().expect("non-empty page").id.clone();
            page = store.get_messages_page(&tab.id, None, Some(&oldest_id), Some(3));
            assert_eq!(page.total_count, msgs.len());
            assert!(!page.incremental);
            assert!(
                !page.messages.is_empty(),
                "has_more=true yielded empty page"
            );
            let mut next = page.messages.clone();
            next.extend(collected);
            collected = next;
        }
        assert_eq!(
            collected, msgs,
            "backward pagination reconstruction mismatch"
        );
        // Pinned message summary list must match stored pinned messages regardless of page limit.
        let mut expected_pinned: Vec<_> = msgs
            .iter()
            .filter(|m| m.pinned)
            .map(crate::content::replies::message_pinned_summary)
            .collect();
        expected_pinned.sort_by(|a, b| {
            b.pinned_at
                .cmp(&a.pinned_at)
                .then_with(|| b.created_at.cmp(&a.created_at))
                .then_with(|| b.id.cmp(&a.id))
        });
        let latest_snap = store
            .get_tab_messages_page(&tab.id, None, None, Some(1))
            .expect("tab exists");
        assert_eq!(
            latest_snap.pinned_messages, expected_pinned,
            "pinned_messages mismatch under page limit=1 for tab {}",
            tab.id
        );
    }

    // Verify no leaked skill instruction entries remain outside live queued messages.
    let idx = lock_or_recover(&store.index);
    for key in idx.queued_skill_instructions.keys() {
        assert!(
            live_queued_ids.contains(key),
            "leaked queued_skill_instructions key {key}"
        );
    }
}

fn verify_page_query(store: &StateStore, tab_id: &str, mode: &PageMode) {
    let all = store.get_messages(tab_id);
    match mode {
        PageMode::Latest(limit) => {
            let page = store.get_messages_page(tab_id, None, None, *limit);
            assert_eq!(page.total_count, all.len());
            assert!(!page.incremental);
            match limit {
                Some(raw) => {
                    let clamped = (*raw).clamp(1, MAX_MESSAGES_PAGE_LIMIT);
                    let start = all.len().saturating_sub(clamped);
                    assert_eq!(page.messages, all[start..]);
                    assert_eq!(page.has_more, start > 0);
                }
                None => {
                    assert_eq!(page.messages, all);
                    assert!(!page.has_more);
                }
            }
        }
        PageMode::AfterIndex(idx, limit) => {
            let Some(tab) = store.get_tab(tab_id) else {
                return;
            };
            let after_seq = if tab.seq == 0 {
                0
            } else {
                (*idx as u64) % (tab.seq + 1)
            };
            let snap = store
                .get_tab_messages_page(tab_id, Some(after_seq), None, *limit)
                .expect("tab exists");
            let page = snap.page;
            assert_eq!(snap.seq, tab.seq);
            assert_eq!(page.total_count, all.len());
            if after_seq == tab.seq {
                assert!(page.incremental);
                assert!(page.messages.is_empty());
                assert_eq!(
                    page.prev_message_id.as_deref(),
                    all.last().map(|m| m.id.as_str())
                );
            } else if page.incremental {
                if !page.messages.is_empty() {
                    let pos = all
                        .iter()
                        .position(|m| m.id == page.messages[0].id)
                        .expect("incremental start exists");
                    assert_eq!(page.messages, all[pos..]);
                    assert_eq!(page.has_more, pos > 0);
                    let expected_prev = pos.checked_sub(1).map(|i| all[i].id.as_str());
                    assert_eq!(page.prev_message_id.as_deref(), expected_prev);
                }
            } else {
                let page_size = limit
                    .map(|n| n.clamp(1, MAX_MESSAGES_PAGE_LIMIT))
                    .unwrap_or(DEFAULT_MESSAGES_PAGE_LIMIT);
                let start = all.len().saturating_sub(page_size);
                assert_eq!(page.messages, all[start..]);
                assert_eq!(page.has_more, start > 0);
            }
        }
        PageMode::AfterUnknown(limit) => {
            let tab_seq = store.get_tab(tab_id).map_or(0, |t| t.seq);
            let page = store.get_messages_page(tab_id, Some(tab_seq + 100), None, *limit);
            let page_size = limit
                .map(|n| n.clamp(1, MAX_MESSAGES_PAGE_LIMIT))
                .unwrap_or(DEFAULT_MESSAGES_PAGE_LIMIT);
            let start = all.len().saturating_sub(page_size);
            assert_eq!(page.total_count, all.len());
            assert!(!page.incremental);
            assert_eq!(page.messages, all[start..]);
            assert_eq!(page.has_more, start > 0);
        }
        PageMode::BeforeIndex(idx, limit) => {
            if all.is_empty() {
                return;
            }
            let pos = idx % all.len();
            let anchor = all[pos].id.clone();
            let page = store.get_messages_page(tab_id, None, Some(&anchor), *limit);
            let page_size = limit
                .map(|n| n.clamp(1, MAX_MESSAGES_PAGE_LIMIT))
                .unwrap_or(DEFAULT_MESSAGES_PAGE_LIMIT);
            let start = pos.saturating_sub(page_size);
            assert_eq!(page.total_count, all.len());
            assert!(!page.incremental);
            assert_eq!(page.messages, all[start..pos]);
            assert_eq!(page.has_more, start > 0);
        }
        PageMode::BeforeUnknown(limit) => {
            let page = store.get_messages_page(tab_id, None, Some("missing_before"), *limit);
            assert_eq!(page.total_count, all.len());
            assert!(!page.incremental);
            assert!(!page.has_more);
            assert!(page.messages.is_empty());
        }
    }
}

fn run_store_actions(actions: &[StoreAction]) {
    let scratch = ScratchDir::new("store");
    let mut store = StateStore::open_in(scratch.root.clone());
    let mut model_msgs: HashMap<String, Vec<ChatMessage>> = HashMap::new();
    let mut next_msg_seq = 1usize;
    let mut next_ts = 10_000i64;
    let agents = ["claude", "codex", "agy", "shell"];
    let statuses = [
        TabStatus::Idle,
        TabStatus::Working,
        TabStatus::Blocked,
        TabStatus::Done,
    ];
    let overrides = [
        None,
        Some(PermissionMode::FullAccess),
        Some(PermissionMode::Plan),
        None,
    ];

    for action in actions {
        let open_tabs = store.list_tabs().tabs;
        match action {
            StoreAction::CreateTab(agent_idx) => {
                let agent = agents[(*agent_idx as usize) % agents.len()];
                let res = store.create_tab(agent, None, None, None, None, None, None);
                if open_tabs.len() >= MAX_OPEN_TABS {
                    assert_eq!(res.unwrap_err(), CreateTabError::OpenTabLimitReached);
                } else {
                    let tab = res.expect("create_tab under limit");
                    model_msgs.insert(tab.id, Vec::new());
                }
            }
            StoreAction::UpdateTab {
                tab_idx,
                status_idx,
                unread,
            } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    let status = statuses[(*status_idx as usize) % statuses.len()];
                    let updated = store.update_tab(
                        &tab.id,
                        TabPatch {
                            status: Some(status),
                            unread: Some(*unread),
                            ..Default::default()
                        },
                    );
                    assert_eq!(updated.expect("tab exists").status, status);
                }
            }
            StoreAction::DeleteTab(tab_idx) => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    let archived = store.delete_tab(&tab.id);
                    assert!(archived.is_some());
                    if let Some(msgs) = model_msgs.get_mut(&tab.id) {
                        for m in msgs.iter_mut() {
                            if m.status == MessageStatus::Streaming {
                                m.status = MessageStatus::Interrupted;
                            }
                        }
                    }
                }
            }
            StoreAction::ReviveTab(closed_idx) => {
                let closed = store.list_closed_tabs();
                if let Some(target) = closed.get(closed_idx % closed.len().max(1)) {
                    let res = store.revive_tab(&target.id);
                    if open_tabs.len() >= MAX_OPEN_TABS {
                        assert_eq!(res.unwrap_err(), ReviveTabError::OpenTabLimitReached);
                    } else {
                        let revived = res.expect("revive under limit");
                        assert_eq!(revived.id, target.id);
                        assert!(revived.closed_at.is_none());
                    }
                }
            }
            StoreAction::AddMessage {
                tab_idx,
                streaming,
                has_tool,
            } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    let id = format!("m_{next_msg_seq}");
                    next_msg_seq += 1;
                    next_ts += 1;
                    let msg = make_message(id, &tab.id, *streaming, *has_tool, next_ts);
                    store.add_message(&tab.id, msg.clone());
                    model_msgs.entry(tab.id.clone()).or_default().push(msg);
                }
            }
            StoreAction::AppendDelta {
                tab_idx,
                text,
                thinking,
            } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    if let Some(last) = model_msgs.get_mut(&tab.id).and_then(|v| v.last_mut()) {
                        next_ts += 1;
                        let ok = store.append_message_delta(
                            &tab.id,
                            &last.id,
                            text.as_deref(),
                            thinking.as_deref(),
                            next_ts,
                        );
                        assert!(ok.is_some());
                        apply_message_delta(last, text.as_deref(), thinking.as_deref(), next_ts);
                    }
                }
            }
            StoreAction::UpsertToolCall {
                tab_idx,
                tool_num,
                done,
            } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    if let Some(last) = model_msgs.get_mut(&tab.id).and_then(|v| v.last_mut()) {
                        next_ts += 1;
                        let tc = ToolCallItem {
                            id: format!("pbt_tc_{tool_num}"),
                            name: "Bash".to_string(),
                            input_summary: format!("cmd {tool_num}"),
                            input_json: Some(format!(r#"{{"cmd":{tool_num}}}"#)),
                            output: done.then(|| format!("out_{tool_num}")),
                            status: if *done {
                                ToolCallStatus::Done
                            } else {
                                ToolCallStatus::Running
                            },
                            duration_ms: done.then_some(42),
                            has_details: false,
                        };
                        let ok = store.upsert_tool_call(&tab.id, &last.id, tc.clone(), next_ts);
                        assert!(ok.is_some());
                        apply_tool_call_upsert(last, tc, next_ts);
                    }
                }
            }
            StoreAction::ReplaceLast { tab_idx, finalize } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    if let Some(last) = model_msgs.get_mut(&tab.id).and_then(|v| v.last_mut()) {
                        if *finalize {
                            last.status = MessageStatus::Complete;
                        }
                        last.text.push('!');
                        // Mutating the canonical message in place via `update_message` must
                        // automatically preserve out-of-band pin metadata.
                        let finalize_flag = *finalize;
                        let stored = store
                            .update_message(&tab.id, &last.id, |m| {
                                if finalize_flag {
                                    m.status = MessageStatus::Complete;
                                }
                                m.text.push('!');
                            })
                            .map(|(m, _, _)| m)
                            .expect("message exists");
                        assert_eq!(stored.pinned, last.pinned);
                        assert_eq!(stored.pinned_at, last.pinned_at);
                    }
                }
            }
            StoreAction::SetMessagePinned {
                tab_idx,
                msg_idx,
                pinned,
            } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    if let Some(msgs) = model_msgs.get_mut(&tab.id) {
                        if !msgs.is_empty() {
                            let target_idx = msg_idx % msgs.len();
                            let target = &mut msgs[target_idx];
                            let prev_pinned = target.pinned;
                            let (updated, changed_seq) = store
                                .set_message_pinned(&tab.id, &target.id, *pinned, next_ts)
                                .expect("message exists");
                            assert_eq!(updated.pinned, *pinned);
                            if prev_pinned == *pinned {
                                assert!(changed_seq.is_none(), "no-op pin must not bump seq");
                            } else {
                                assert!(changed_seq.is_some(), "pin transition must bump seq");
                                target.pinned = *pinned;
                                target.pinned_at = updated.pinned_at;
                                target.updated_at = updated.updated_at;
                            }
                        }
                    }
                }
            }
            StoreAction::UpsertArtifact {
                tab_idx,
                art_num,
                ver,
            } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    if let Some(last) = model_msgs.get(&tab.id).and_then(|v| v.last()) {
                        let art = HtmlArtifact {
                            id: format!("art_{art_num}"),
                            tab_id: tab.id.clone(),
                            message_id: Some(last.id.clone()),
                            title: format!("Title v{ver}"),
                            mime_type: "text/html".to_string(),
                            bytes: 42,
                            sha256: None,
                            created_at: 1,
                            updated_at: Some(i64::from(*ver)),
                            gist_id: None,
                            gist_url: None,
                        };
                        let updated = store.upsert_message_artifact(&tab.id, &last.id, art);
                        assert!(updated.is_some());
                    }
                }
            }
            StoreAction::RefreshArtifact {
                tab_idx,
                art_num,
                ver,
            } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    let art = HtmlArtifact {
                        id: format!("art_{art_num}"),
                        tab_id: tab.id.clone(),
                        message_id: None,
                        title: format!("Refreshed v{ver}"),
                        mime_type: "text/html".to_string(),
                        bytes: 64,
                        sha256: None,
                        created_at: 1,
                        updated_at: Some(i64::from(*ver) + 10),
                        gist_id: None,
                        gist_url: None,
                    };
                    let _ = store.refresh_message_artifact(&tab.id, &art);
                }
            }
            StoreAction::Enqueue {
                tab_idx,
                text,
                override_idx,
                with_skill,
            } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    let skills = if *with_skill {
                        vec![MessageSkillInput {
                            id: "sk1".to_string(),
                            name: "Skill 1".to_string(),
                            instructions: "Do something".to_string(),
                        }]
                    } else {
                        Vec::new()
                    };
                    let res = store.enqueue_message(
                        &tab.id,
                        text,
                        overrides[(*override_idx as usize) % overrides.len()],
                        &[],
                        &skills,
                        None,
                        None,
                    );
                    if tab.queued_messages.len() >= MAX_QUEUED_MESSAGES_PER_TAB {
                        assert_eq!(res.unwrap_err(), EnqueueMessageError::QueueFull);
                    } else {
                        let (updated, item) = res.expect("enqueue under cap");
                        assert_eq!(updated.queued_messages.last().unwrap().id, item.id);
                    }
                }
            }
            StoreAction::RemoveQueued { tab_idx, q_idx } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    if let Some(item) = tab
                        .queued_messages
                        .get(q_idx % tab.queued_messages.len().max(1))
                    {
                        let updated = store
                            .remove_queued_message(&tab.id, &item.id)
                            .expect("tab exists");
                        assert!(updated.queued_messages.iter().all(|q| q.id != item.id));
                    }
                }
            }
            StoreAction::PopNextQueued(tab_idx) => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    let popped = store.pop_next_queued_message(&tab.id);
                    if tab.queued_messages.is_empty() {
                        assert!(popped.is_none());
                    } else {
                        let (_, item, _) = popped.expect("non-empty queue pops FIFO");
                        assert_eq!(item.id, tab.queued_messages[0].id);
                    }
                }
            }
            StoreAction::PopAllQueued(tab_idx) => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    let (updated, popped) = store.pop_queued_messages(&tab.id).expect("tab exists");
                    assert!(updated.queued_messages.is_empty());
                    assert_eq!(popped.len(), tab.queued_messages.len());
                }
            }
            StoreAction::QueryPage { tab_idx, mode } => {
                if let Some(tab) = open_tabs.get(tab_idx % open_tabs.len().max(1)) {
                    verify_page_query(&store, &tab.id, mode);
                }
            }
            StoreAction::SaveAndReload => {
                let pre_reload_msgs: HashMap<String, Vec<ChatMessage>> = open_tabs
                    .iter()
                    .map(|t| (t.id.clone(), store.get_messages(&t.id)))
                    .collect();
                store.save_now().expect("save_now");
                let reloaded = StateStore::open_in(scratch.root.clone());
                let resp = reloaded.list_tabs();
                for tab in &resp.tabs {
                    assert_ne!(
                        tab.status,
                        TabStatus::Working,
                        "reloaded tab must not remain working"
                    );
                    let msgs = reloaded.get_messages(&tab.id);
                    for msg in &msgs {
                        assert_ne!(
                            msg.status,
                            MessageStatus::Streaming,
                            "reloaded message must not remain streaming"
                        );
                    }
                    if let Some(before) = pre_reload_msgs.get(&tab.id) {
                        assert_eq!(msgs.len(), before.len(), "reload message count mismatch");
                        for (after_m, before_m) in msgs.iter().zip(before.iter()) {
                            assert_eq!(after_m.id, before_m.id);
                            assert_eq!(after_m.text, before_m.text);
                            assert_eq!(after_m.thinking, before_m.thinking);
                            assert_eq!(after_m.tool_calls, before_m.tool_calls);
                            assert_eq!(after_m.segments, before_m.segments);
                            assert_eq!(after_m.artifacts, before_m.artifacts);
                            assert_eq!(after_m.pinned, before_m.pinned);
                            assert_eq!(after_m.pinned_at, before_m.pinned_at);
                            assert_eq!(after_m.reply_to, before_m.reply_to);
                        }
                    }
                }
                // Sync model statuses for restarted messages.
                for msgs in model_msgs.values_mut() {
                    for m in msgs.iter_mut() {
                        if m.status == MessageStatus::Streaming {
                            m.status = MessageStatus::Interrupted;
                        }
                    }
                }
                store = reloaded;
            }
        }
        assert_store_invariants(&store, &model_msgs);
    }
}

proptest! {
    #![proptest_config(pbt_config(48))]

    #[test]
    fn stateful_store_lifecycle_pagination_queues_and_reload(
        actions in prop::collection::vec(arb_store_action(), 6..32),
    ) {
        run_store_actions(&actions);
    }
}

proptest! {
    #![proptest_config(pbt_config(160))]

    #[test]
    fn throughput_window_expiry_and_serde_roundtrip(
        samples in prop::collection::vec(
            (0usize..3, 0usize..3, 0i64..200_000_000i64, 0u64..10_000u64, 0u64..120_000u64),
            1..25,
        ),
        query_offset in 0i64..(THROUGHPUT_RETENTION_MS + 10_000_000),
    ) {
        let agents = ["claude", "codex", "agy"];
        let models = ["m1", "m2", "m3"];
        let mut t = Throughput::default();
        let mut max_at = 0i64;
        for (a_idx, m_idx, at, tokens, duration_ms) in &samples {
            t.record(agents[*a_idx], models[*m_idx], *at, *tokens, *duration_ms);
            if *tokens > 0 && *duration_ms > 0 {
                max_at = max_at.max(*at);
            }
        }
        let now = max_at.saturating_add(query_offset);
        let rates = t.rates(now);
        for rate in &rates {
            prop_assert!(rate.tokens_per_second.is_finite());
            prop_assert!(rate.tokens_per_second > 0.0);
            prop_assert!(rate.expires_at > now);
        }
        // JSON roundtrip must preserve exact rates.
        let encoded = serde_json::to_string(&t).expect("serialize throughput");
        let decoded: Throughput = serde_json::from_str(&encoded).expect("deserialize throughput");
        prop_assert_eq!(decoded.rates(now), rates);

        // Verify exact window arithmetic for a single (agent, model) pair.
        let expected_a0_m0: Vec<(i64, u64, u64)> = samples
            .iter()
            .filter(|(a, m, _, tok, dur)| *a == 0 && *m == 0 && *tok > 0 && *dur > 0)
            .map(|(_, _, at, tok, dur)| (*at, *tok, *dur))
            .collect();
        if let Some(latest) = expected_a0_m0.iter().map(|(at, _, _)| *at).max() {
            let in_window: Vec<_> = expected_a0_m0
                .iter()
                .filter(|(at, _, _)| *at >= latest.saturating_sub(THROUGHPUT_WINDOW_MS))
                .collect();
            let expires = latest.saturating_add(THROUGHPUT_RETENTION_MS);
            let found = decoded
                .rates(now)
                .into_iter()
                .find(|r| r.agent == "claude" && r.model == "m1");
            if now >= expires {
                prop_assert!(found.is_none());
            } else {
                let sum_tok: f64 = in_window.iter().map(|(_, tok, _)| *tok as f64).sum();
                let sum_dur: f64 = in_window.iter().map(|(_, _, dur)| *dur as f64).sum();
                let expected_tps = sum_tok * 1000.0 / sum_dur;
                let actual = found.expect("expected active rate");
                prop_assert!((actual.tokens_per_second - expected_tps).abs() < 1e-6);
            }
        }

        // Pruning at far future removes everything.
        let mut pruned = decoded;
        let far_future = max_at.saturating_add(THROUGHPUT_RETENTION_MS).saturating_add(1);
        pruned.prune(far_future);
        prop_assert!(pruned.rates(far_future).is_empty());
    }

    #[test]
    fn apply_message_delta_is_chunk_split_equivalent(
        text in arb_small_text(),
        thinking in arb_small_text(),
        split_ratio in 0usize..=100,
        start_with_tool in any::<bool>(),
    ) {
        let mut whole = make_message("m1".to_string(), "t1", true, start_with_tool, 1);
        let mut chunked = whole.clone();

        apply_message_delta(&mut whole, Some(&text), Some(&thinking), 2);

        let text_chars: Vec<char> = text.chars().collect();
        let t_cut = (text_chars.len() * split_ratio) / 100;
        let t1: String = text_chars[..t_cut].iter().collect();
        let t2: String = text_chars[t_cut..].iter().collect();

        let think_chars: Vec<char> = thinking.chars().collect();
        let th_cut = (think_chars.len() * split_ratio) / 100;
        let th1: String = think_chars[..th_cut].iter().collect();
        let th2: String = think_chars[th_cut..].iter().collect();

        apply_message_delta(&mut chunked, Some(&t1), Some(&th1), 2);
        apply_message_delta(&mut chunked, Some(&t2), Some(&th2), 2);

        prop_assert_eq!(chunked.text, whole.text);
        prop_assert_eq!(chunked.thinking, whole.thinking);
        prop_assert_eq!(chunked.segments, whole.segments);
    }
}
