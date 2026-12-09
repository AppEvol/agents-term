use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use crate::content::replies::message_pinned_summary;
use crate::protocol::{
    ChatMessage, MessageRole, MessageSegmentType, PinnedMessageSummary, QueuedMessage, TabRecord,
};
use crate::sys::util::{lock_or_recover, sanitize_persisted_assistant_text, strip_work_done_token};

use super::index::trim_non_empty;
use super::{
    MessagesPage, DEFAULT_MESSAGES_PAGE_LIMIT, MAX_MESSAGES_PAGE_LIMIT, MAX_MUTATIONS_PER_TAB,
    SAVE_DEBOUNCE,
};

pub(super) const COMPACTION_DEAD_RECORDS_THRESHOLD: usize = 16;
pub(super) const COMPACTION_DEAD_BYTES_THRESHOLD: usize = 64 * 1024;

pub(super) fn sanitize_persisted_assistant_message(msg: &mut ChatMessage) -> bool {
    if msg.role != MessageRole::Assistant {
        return false;
    }
    let mut modified = false;
    if let Some(cleaned) = sanitize_persisted_assistant_text(&msg.text) {
        if cleaned != msg.text {
            msg.text = cleaned;
            modified = true;
        }
    }
    let needs_segment_check = msg.segments.iter().any(|s| {
        s.seg_type == MessageSegmentType::Text && s.text.as_deref().is_some_and(|t| t.contains('<'))
    });
    if needs_segment_check {
        let mut saw_visible_text = false;
        let mut new_segments = Vec::with_capacity(msg.segments.len());
        let mut segs_modified = false;
        for mut seg in std::mem::take(&mut msg.segments) {
            if seg.seg_type == MessageSegmentType::Text {
                if let Some(ref raw) = seg.text {
                    let cleaned_opt = if !saw_visible_text {
                        sanitize_persisted_assistant_text(raw)
                    } else {
                        strip_work_done_token(raw)
                    };
                    if let Some(cleaned) = cleaned_opt {
                        if cleaned != *raw {
                            segs_modified = true;
                            if cleaned.is_empty() {
                                continue;
                            }
                            if !cleaned.trim().is_empty() {
                                saw_visible_text = true;
                            }
                            seg.text = Some(cleaned);
                        } else if !raw.trim().is_empty() {
                            saw_visible_text = true;
                        }
                    } else if !raw.trim().is_empty() {
                        saw_visible_text = true;
                    }
                }
            }
            new_segments.push(seg);
        }
        msg.segments = new_segments;
        if segs_modified {
            modified = true;
        }
    }
    modified
}

/// Recorded outcome for an idempotent prompt mutation (`clientMutationId`) on a tab.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MutationOutcome {
    Queued {
        queued_message_id: String,
    },
    Turn {
        user_message_id: String,
        assistant_message_id: String,
    },
    Removed,
}

#[derive(Default)]
pub(super) struct TabMutationDedup {
    order: VecDeque<String>,
    pub(super) entries: HashMap<String, MutationOutcome>,
}

impl TabMutationDedup {
    pub(super) fn get(&self, id: &str) -> Option<&MutationOutcome> {
        self.entries.get(id)
    }

    pub(super) fn record(&mut self, id: String, outcome: MutationOutcome) {
        if let Some(existing) = self.entries.get_mut(&id) {
            *existing = outcome;
            return;
        }
        while self.entries.len() >= MAX_MUTATIONS_PER_TAB {
            let Some(oldest) = self.order.pop_front() else {
                break;
            };
            self.entries.remove(&oldest);
        }
        self.order.push_back(id.clone());
        self.entries.insert(id, outcome);
    }

    pub(super) fn rebuild(msgs: &[ChatMessage], queued: &[QueuedMessage]) -> Self {
        let mut dedup = Self::default();
        for (idx, msg) in msgs.iter().enumerate() {
            if msg.role != MessageRole::User {
                continue;
            }
            let mut_ids: Vec<String> = msg
                .client_mutation_id
                .as_deref()
                .into_iter()
                .chain(msg.merged_client_mutation_ids.iter().map(String::as_str))
                .filter_map(|id| trim_non_empty(Some(id)))
                .collect();
            if mut_ids.is_empty() {
                continue;
            }
            if let Some(assistant) = msgs[idx + 1..]
                .iter()
                .take_while(|m| m.role != MessageRole::User)
                .find(|m| m.role == MessageRole::Assistant)
            {
                for mut_id in mut_ids {
                    dedup.record(
                        mut_id,
                        MutationOutcome::Turn {
                            user_message_id: msg.id.clone(),
                            assistant_message_id: assistant.id.clone(),
                        },
                    );
                }
            }
        }
        for q in queued {
            if let Some(mut_id) = trim_non_empty(q.client_mutation_id.as_deref()) {
                dedup.record(
                    mut_id,
                    MutationOutcome::Queued {
                        queued_message_id: q.id.clone(),
                    },
                );
            }
        }
        dedup
    }

    #[cfg(test)]
    pub(super) fn len(&self) -> usize {
        self.entries.len()
    }
}

/// On-disk statistics for a tab's append-only `messages.jsonl` file.
#[derive(Clone, Default, Debug)]
pub(super) struct LogStats {
    pub(super) live_records: usize,
    pub(super) live_bytes: usize,
    pub(super) total_records: usize,
    pub(super) total_bytes: usize,
    pub(super) file_exists: bool,
    /// Per-message byte length (including trailing `\n`) of the latest persisted line.
    pub(super) persisted_msg_bytes: HashMap<String, usize>,
}

impl LogStats {
    pub(super) fn dead_records(&self) -> usize {
        self.total_records.saturating_sub(self.live_records)
    }

    pub(super) fn dead_bytes(&self) -> usize {
        self.total_bytes.saturating_sub(self.live_bytes)
    }

    pub(super) fn should_compact(&self) -> bool {
        let dead_records = self.dead_records();
        let dead_bytes = self.dead_bytes();
        dead_records >= COMPACTION_DEAD_RECORDS_THRESHOLD
            || (dead_bytes >= COMPACTION_DEAD_BYTES_THRESHOLD
                && self.total_bytes >= self.live_bytes.saturating_mul(2))
    }

    /// Returns true if appending the given dirty message IDs would cross a compaction threshold.
    pub(super) fn projected_should_compact(&self, dirty_msg_revs: &HashMap<String, u64>) -> bool {
        if self.should_compact() {
            return true;
        }
        let mut extra_dead_records = 0usize;
        let mut extra_dead_bytes = 0usize;
        for msg_id in dirty_msg_revs.keys() {
            if let Some(&old_len) = self.persisted_msg_bytes.get(msg_id) {
                extra_dead_records += 1;
                extra_dead_bytes = extra_dead_bytes.saturating_add(old_len);
            }
        }
        let proj_dead_records = self.dead_records().saturating_add(extra_dead_records);
        let proj_dead_bytes = self.dead_bytes().saturating_add(extra_dead_bytes);
        proj_dead_records >= COMPACTION_DEAD_RECORDS_THRESHOLD
            || (proj_dead_bytes >= COMPACTION_DEAD_BYTES_THRESHOLD
                && proj_dead_bytes >= self.live_bytes)
    }

    pub(super) fn record_appended(&mut self, written: &[(String, usize)]) {
        for (msg_id, len) in written {
            self.total_records += 1;
            self.total_bytes += *len;
            if let Some(old_len) = self.persisted_msg_bytes.insert(msg_id.clone(), *len) {
                self.live_bytes = self.live_bytes.saturating_sub(old_len) + *len;
            } else {
                self.live_records += 1;
                self.live_bytes += *len;
            }
        }
        self.file_exists = true;
    }

    pub(super) fn record_compacted(&mut self, written: &[(String, usize)]) {
        self.persisted_msg_bytes.clear();
        let mut total = 0usize;
        for (msg_id, len) in written {
            if let Some(old_len) = self.persisted_msg_bytes.insert(msg_id.clone(), *len) {
                total = total.saturating_sub(old_len) + *len;
            } else {
                total += *len;
            }
        }
        self.live_records = self.persisted_msg_bytes.len();
        self.total_records = written.len();
        self.live_bytes = total;
        self.total_bytes = written.iter().map(|(_, len)| *len).sum();
        self.file_exists = true;
    }
}

pub(super) struct TabMessageDirty {
    pub(super) revision: u64,
    pub(super) due_at: Instant,
    /// Earliest `due_at` requested by mutations arriving while a save snapshot is in flight.
    pub(super) post_snapshot_due_at: Option<Instant>,
    /// Message ID -> revision at last mutation (only messages dirty since last commit).
    pub(super) dirty_msg_revs: HashMap<String, u64>,
    pub(super) needs_compaction: bool,
    pub(super) migrating_from_v1: bool,
}

pub(super) enum TabMessageSavePlan {
    Compact {
        revision: u64,
        messages: Vec<Arc<ChatMessage>>,
        dirty_revs_snap: HashMap<String, u64>,
        migrating_from_v1: bool,
    },
    Append {
        revision: u64,
        entries: Vec<(String, u64, Arc<ChatMessage>)>,
    },
}

pub(super) fn estimate_message_json_bytes(m: &ChatMessage) -> usize {
    let tools: usize = m
        .tool_calls
        .iter()
        .map(|t| {
            t.input_summary.len()
                + t.input_json.as_ref().map_or(0, String::len)
                + t.output.as_ref().map_or(0, String::len)
                + 128
        })
        .sum();
    let segs: usize = m
        .segments
        .iter()
        .map(|s| s.text.as_ref().map_or(0, String::len) + 48)
        .sum();
    let payload = m.text.len() + m.thinking.as_ref().map_or(0, String::len) + tools + segs + 256;
    payload + (payload / 10) + 16
}

pub(super) struct TabMessageState {
    pub(super) is_open: bool,
    pub(super) messages: Vec<Arc<ChatMessage>>,
    /// Per-message `updated_seq` in lockstep with `messages` (in-memory only).
    pub(super) message_seqs: Vec<u64>,
    /// Latest index in `messages` for each `msg.id` (O(1) hot-path lookups).
    pub(super) msg_index_by_id: HashMap<String, usize>,
    pub(super) mutation_dedup: TabMutationDedup,
    revision: u64,
    pub(super) dirty: Option<TabMessageDirty>,
    pub(super) log_stats: LogStats,
}

impl TabMessageState {
    pub(super) fn new_open() -> Self {
        Self {
            is_open: true,
            messages: Vec::new(),
            message_seqs: Vec::new(),
            msg_index_by_id: HashMap::new(),
            mutation_dedup: TabMutationDedup::default(),
            revision: 0,
            dirty: None,
            log_stats: LogStats::default(),
        }
    }

    pub(super) fn from_loaded(
        is_open: bool,
        messages: Vec<ChatMessage>,
        mutation_dedup: TabMutationDedup,
        log_stats: LogStats,
    ) -> Self {
        let len = messages.len();
        let mut msg_index_by_id = HashMap::with_capacity(len);
        let mut arc_msgs = Vec::with_capacity(len);
        for (idx, msg) in messages.into_iter().enumerate() {
            msg_index_by_id.insert(msg.id.clone(), idx);
            arc_msgs.push(Arc::new(msg));
        }
        Self {
            is_open,
            messages: arc_msgs,
            message_seqs: (1..=len as u64).collect(),
            msg_index_by_id,
            mutation_dedup,
            revision: 0,
            dirty: None,
            log_stats,
        }
    }

    fn next_revision(&mut self) -> u64 {
        self.revision += 1;
        self.revision
    }

    pub(super) fn mark_msg_dirty(&mut self, msg_id: String, delay: Duration) -> bool {
        let rev = self.next_revision();
        let target = Instant::now() + delay;
        match self.dirty.as_mut() {
            Some(state) => {
                let tightened = target < state.due_at;
                state.revision = rev;
                state.due_at = state.due_at.min(target);
                state.post_snapshot_due_at = Some(
                    state
                        .post_snapshot_due_at
                        .map_or(target, |prev| prev.min(target)),
                );
                state.dirty_msg_revs.insert(msg_id, rev);
                tightened
            }
            None => {
                let mut dirty_msg_revs = HashMap::with_capacity(1);
                dirty_msg_revs.insert(msg_id, rev);
                self.dirty = Some(TabMessageDirty {
                    revision: rev,
                    due_at: target,
                    post_snapshot_due_at: None,
                    dirty_msg_revs,
                    needs_compaction: false,
                    migrating_from_v1: false,
                });
                true
            }
        }
    }

    pub(super) fn mark_compaction(&mut self, migrating_from_v1: bool, delay: Duration) -> bool {
        let rev = self.next_revision();
        let target = Instant::now() + delay;
        match self.dirty.as_mut() {
            Some(state) => {
                let tightened = target < state.due_at;
                state.revision = rev;
                state.due_at = state.due_at.min(target);
                state.post_snapshot_due_at = Some(
                    state
                        .post_snapshot_due_at
                        .map_or(target, |prev| prev.min(target)),
                );
                state.needs_compaction = true;
                state.migrating_from_v1 |= migrating_from_v1;
                tightened
            }
            None => {
                self.dirty = Some(TabMessageDirty {
                    revision: rev,
                    due_at: target,
                    post_snapshot_due_at: None,
                    dirty_msg_revs: HashMap::new(),
                    needs_compaction: true,
                    migrating_from_v1,
                });
                true
            }
        }
    }

    pub(super) fn find_msg_pos(&self, msg_id: &str) -> Option<usize> {
        if let Some(&idx) = self.msg_index_by_id.get(msg_id) {
            if self.messages.get(idx).is_some_and(|m| m.id == msg_id) {
                return Some(idx);
            }
        }
        self.messages.iter().rposition(|m| m.id == msg_id)
    }

    pub(super) fn pinned_messages(&self) -> Vec<PinnedMessageSummary> {
        let mut pinned: Vec<PinnedMessageSummary> = self
            .messages
            .iter()
            .filter(|m| m.pinned)
            .map(|m| message_pinned_summary(m))
            .collect();
        pinned.sort_by(|a, b| {
            b.pinned_at
                .cmp(&a.pinned_at)
                .then_with(|| b.created_at.cmp(&a.created_at))
                .then_with(|| b.id.cmp(&a.id))
        });
        pinned
    }

    pub(super) fn push_message(&mut self, msg: ChatMessage, seq: u64) {
        let idx = self.messages.len();
        self.msg_index_by_id.insert(msg.id.clone(), idx);
        if self.message_seqs.len() < idx {
            self.message_seqs.resize(idx, 0);
        }
        self.messages.push(Arc::new(msg));
        self.message_seqs.push(seq);
    }

    pub(super) fn replace_or_push(&mut self, updated: ChatMessage, seq: u64) {
        let len = self.messages.len();
        if self.message_seqs.len() < len {
            self.message_seqs.resize(len, 0);
        }
        let id = updated.id.clone();
        let updated = Arc::new(updated);
        if let Some(pos) = self.find_msg_pos(&id) {
            self.messages[pos] = updated;
            self.message_seqs[pos] = seq;
            self.msg_index_by_id.insert(id, pos);
        } else {
            let idx = self.messages.len();
            self.messages.push(updated);
            self.message_seqs.push(seq);
            self.msg_index_by_id.insert(id, idx);
        }
    }

    pub(super) fn get_messages_page(
        &self,
        tab_seq: u64,
        after_seq: Option<u64>,
        before: Option<&str>,
        limit: Option<usize>,
    ) -> MessagesPage {
        let all = &self.messages;
        let clone_slice = |slice: &[Arc<ChatMessage>]| -> Vec<ChatMessage> {
            slice.iter().map(|m| (**m).clone()).collect()
        };
        let total_count = all.len();
        let clamped_limit = limit.map(|n| n.clamp(1, MAX_MESSAGES_PAGE_LIMIT));

        if let Some(after_seq) = after_seq {
            if after_seq == tab_seq {
                return MessagesPage {
                    messages: Vec::new(),
                    has_more: false,
                    total_count,
                    incremental: true,
                    prev_message_id: all.last().map(|m| m.id.clone()),
                };
            }
            if after_seq < tab_seq {
                let first_pos = self.message_seqs.iter().position(|&v| v > after_seq);
                match first_pos {
                    None => {
                        return MessagesPage {
                            messages: Vec::new(),
                            has_more: false,
                            total_count,
                            incremental: true,
                            prev_message_id: all.last().map(|m| m.id.clone()),
                        };
                    }
                    Some(pos) => {
                        let max_inc = clamped_limit.unwrap_or(MAX_MESSAGES_PAGE_LIMIT);
                        if total_count - pos <= max_inc {
                            return MessagesPage {
                                messages: clone_slice(&all[pos..]),
                                has_more: pos > 0,
                                total_count,
                                incremental: true,
                                prev_message_id: pos.checked_sub(1).map(|i| all[i].id.clone()),
                            };
                        }
                    }
                }
            }
            let page_size = clamped_limit.unwrap_or(DEFAULT_MESSAGES_PAGE_LIMIT);
            let start = total_count.saturating_sub(page_size);
            return MessagesPage {
                messages: clone_slice(&all[start..]),
                has_more: start > 0,
                total_count,
                incremental: false,
                prev_message_id: None,
            };
        }

        if let Some(before_id) = before.map(str::trim).filter(|s| !s.is_empty()) {
            let Some(pos) = all.iter().position(|m| m.id == before_id) else {
                return MessagesPage {
                    messages: Vec::new(),
                    has_more: false,
                    total_count,
                    incremental: false,
                    prev_message_id: None,
                };
            };
            let page_size = clamped_limit.unwrap_or(DEFAULT_MESSAGES_PAGE_LIMIT);
            let start = pos.saturating_sub(page_size);
            return MessagesPage {
                messages: clone_slice(&all[start..pos]),
                has_more: start > 0,
                total_count,
                incremental: false,
                prev_message_id: None,
            };
        }

        match clamped_limit {
            Some(page_size) => {
                let start = total_count.saturating_sub(page_size);
                MessagesPage {
                    messages: clone_slice(&all[start..]),
                    has_more: start > 0,
                    total_count,
                    incremental: false,
                    prev_message_id: None,
                }
            }
            None => MessagesPage {
                messages: clone_slice(all),
                has_more: false,
                total_count,
                incremental: false,
                prev_message_id: None,
            },
        }
    }

    pub(super) fn take_due_save_plan(
        &mut self,
        flush_all: bool,
        now: Instant,
    ) -> Option<TabMessageSavePlan> {
        let dirty = self.dirty.as_mut()?;
        if !flush_all && dirty.due_at > now {
            return None;
        }
        dirty.post_snapshot_due_at = None;
        let revision = dirty.revision;

        let mut indexed_dirty: Vec<(usize, String, u64)> =
            Vec::with_capacity(dirty.dirty_msg_revs.len());
        for (msg_id, &msg_rev) in &dirty.dirty_msg_revs {
            if let Some(idx) = self
                .msg_index_by_id
                .get(msg_id)
                .copied()
                .or_else(|| self.messages.iter().rposition(|m| m.id == *msg_id))
            {
                indexed_dirty.push((idx, msg_id.clone(), msg_rev));
            }
        }

        let compact = dirty.needs_compaction
            || dirty.migrating_from_v1
            || !self.log_stats.file_exists
            || self
                .log_stats
                .projected_should_compact(&dirty.dirty_msg_revs);

        if compact {
            Some(TabMessageSavePlan::Compact {
                revision,
                messages: self.messages.clone(),
                dirty_revs_snap: dirty.dirty_msg_revs.clone(),
                migrating_from_v1: dirty.migrating_from_v1,
            })
        } else if indexed_dirty.is_empty() {
            self.dirty = None;
            None
        } else {
            indexed_dirty.sort_unstable_by_key(|(idx, _, _)| *idx);
            let entries = indexed_dirty
                .into_iter()
                .map(|(idx, msg_id, msg_rev)| (msg_id, msg_rev, Arc::clone(&self.messages[idx])))
                .collect();
            Some(TabMessageSavePlan::Append { revision, entries })
        }
    }

    pub(super) fn commit_compact_save(
        &mut self,
        saved_revision: u64,
        dirty_revs_snap: &HashMap<String, u64>,
        written: &[(String, usize)],
    ) -> bool {
        self.log_stats.record_compacted(written);
        if let Some(dirty) = self.dirty.as_mut() {
            dirty.needs_compaction = false;
            dirty.migrating_from_v1 = false;
            dirty
                .dirty_msg_revs
                .retain(|id, rev| dirty_revs_snap.get(id).is_none_or(|snap| *rev > *snap));
            if dirty.dirty_msg_revs.is_empty() && dirty.revision == saved_revision {
                self.dirty = None;
                return false;
            }
            dirty.due_at = dirty
                .post_snapshot_due_at
                .take()
                .unwrap_or_else(|| Instant::now() + SAVE_DEBOUNCE);
            return true;
        }
        false
    }

    pub(super) fn commit_append_save(
        &mut self,
        saved_revision: u64,
        appended_revs: &[(String, u64)],
        written: &[(String, usize)],
    ) -> bool {
        self.log_stats.record_appended(written);
        if let Some(dirty) = self.dirty.as_mut() {
            for (msg_id, snap_rev) in appended_revs {
                if dirty
                    .dirty_msg_revs
                    .get(msg_id)
                    .is_some_and(|cur| *cur <= *snap_rev)
                {
                    dirty.dirty_msg_revs.remove(msg_id);
                }
            }
            if dirty.dirty_msg_revs.is_empty()
                && !dirty.needs_compaction
                && !dirty.migrating_from_v1
                && dirty.revision == saved_revision
            {
                self.dirty = None;
                return false;
            }
            dirty.due_at = dirty
                .post_snapshot_due_at
                .take()
                .unwrap_or_else(|| Instant::now() + SAVE_DEBOUNCE);
            return true;
        }
        false
    }
}

/// Per-tab message lock domain: independent mutex for message history, per-tab publish lock
/// serializing sequenced mutations + WS broadcasts for this tab, and atomic `seq` so
/// `list_tabs`/`get_tab` hydrate `tab.seq` in O(1) without locking `TabMessageState`.
pub(super) struct TabMessageSlot {
    pub(super) seq: AtomicU64,
    pub(super) dirty_hint: AtomicBool,
    pub(super) publish_lock: Arc<Mutex<()>>,
    pub(super) state: Mutex<TabMessageState>,
}

impl TabMessageSlot {
    pub(super) fn new_open(initial_seq: u64, needs_initial_file: bool) -> Self {
        let mut state = TabMessageState::new_open();
        let dirty_hint = if needs_initial_file {
            state.mark_compaction(false, SAVE_DEBOUNCE);
            true
        } else {
            false
        };
        Self {
            seq: AtomicU64::new(initial_seq),
            dirty_hint: AtomicBool::new(dirty_hint),
            publish_lock: Arc::new(Mutex::new(())),
            state: Mutex::new(state),
        }
    }

    pub(super) fn from_loaded(
        is_open: bool,
        messages: Vec<ChatMessage>,
        mutation_dedup: TabMutationDedup,
        log_stats: LogStats,
        needs_compaction: bool,
        migrating_from_v1: bool,
        dirty_msg_ids: Vec<String>,
    ) -> Self {
        let initial_seq = messages.len() as u64;
        let mut state = TabMessageState::from_loaded(is_open, messages, mutation_dedup, log_stats);
        let mut has_dirty = false;
        if needs_compaction || migrating_from_v1 {
            state.mark_compaction(migrating_from_v1, SAVE_DEBOUNCE);
            has_dirty = true;
        }
        for id in dirty_msg_ids {
            state.mark_msg_dirty(id, SAVE_DEBOUNCE);
            has_dirty = true;
        }
        Self {
            seq: AtomicU64::new(initial_seq),
            dirty_hint: AtomicBool::new(has_dirty),
            publish_lock: Arc::new(Mutex::new(())),
            state: Mutex::new(state),
        }
    }

    pub(super) fn bump_seq_locked(&self, _guard: &TabMessageState) -> u64 {
        let next = self.seq.load(Ordering::Relaxed).saturating_add(1);
        self.seq.store(next, Ordering::Release);
        next
    }

    pub(super) fn seq_load(&self) -> u64 {
        self.seq.load(Ordering::Acquire)
    }

    pub(super) fn set_dirty_hint(&self, dirty: bool) {
        self.dirty_hint.store(dirty, Ordering::Release);
    }
}

/// Lock domain 2: registry mapping `tab_id` -> per-tab `Arc<TabMessageSlot>`.
#[derive(Default)]
pub(super) struct TabMessageRegistry {
    slots: RwLock<HashMap<String, Arc<TabMessageSlot>>>,
}

impl TabMessageRegistry {
    pub(super) fn get(&self, tab_id: &str) -> Option<Arc<TabMessageSlot>> {
        let guard = self
            .slots
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.get(tab_id).cloned()
    }

    pub(super) fn insert(&self, tab_id: String, slot: Arc<TabMessageSlot>) {
        let mut guard = self
            .slots
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.insert(tab_id, slot);
    }

    pub(super) fn get_or_insert_open(&self, tab_id: &str) -> Arc<TabMessageSlot> {
        if let Some(existing) = self.get(tab_id) {
            return existing;
        }
        let mut guard = self
            .slots
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        Arc::clone(
            guard
                .entry(tab_id.to_string())
                .or_insert_with(|| Arc::new(TabMessageSlot::new_open(0, false))),
        )
    }

    pub(super) fn remove_tabs(&self, tab_ids: &[String]) {
        if tab_ids.is_empty() {
            return;
        }
        let mut guard = self
            .slots
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        for id in tab_ids {
            guard.remove(id);
        }
    }

    pub(super) fn replace_all(&self, new_slots: HashMap<String, Arc<TabMessageSlot>>) {
        let mut guard = self
            .slots
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *guard = new_slots;
    }

    pub(super) fn hydrate_tab_seq(&self, tab: &mut TabRecord) {
        let guard = self
            .slots
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(slot) = guard.get(&tab.id) {
            tab.seq = slot.seq_load();
        }
    }

    pub(super) fn hydrate_tabs_seq(&self, tabs: &mut [TabRecord]) {
        let guard = self
            .slots
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        for tab in tabs {
            if let Some(slot) = guard.get(&tab.id) {
                tab.seq = slot.seq_load();
            }
        }
    }

    pub(super) fn dirty_candidates(&self) -> Vec<(String, Arc<TabMessageSlot>)> {
        let guard = self
            .slots
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard
            .iter()
            .filter(|(_, slot)| slot.dirty_hint.load(Ordering::Acquire))
            .map(|(id, slot)| (id.clone(), Arc::clone(slot)))
            .collect()
    }

    pub(super) fn next_due_at(&self) -> Option<Instant> {
        let candidates = self.dirty_candidates();
        let mut earliest: Option<Instant> = None;
        for (_, slot) in candidates {
            let state = lock_or_recover(&slot.state);
            if let Some(dirty) = state.dirty.as_ref() {
                earliest = Some(earliest.map_or(dirty.due_at, |cur| cur.min(dirty.due_at)));
            } else {
                slot.set_dirty_hint(false);
            }
        }
        earliest
    }
}
