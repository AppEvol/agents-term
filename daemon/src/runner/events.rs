use serde_json::Value;
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use crate::harnesses::turn::validate_session_id;
use crate::protocol::{
    AgentSessionRef, ChatMessage, TabPatch, TabRecord, ToolCallItem, ToolCallStatus, WsServerEvent,
};
use crate::store::{apply_message_delta, apply_tool_call_upsert, TabStatusUpdate};
use crate::sys::log::{log_info, log_warn};
use crate::sys::trace;
use crate::sys::util::{
    json_pretty, json_scalar_string, lock_or_recover, now_ms, rand_hex, summarize_tool_input,
    truncate, MutexExt,
};

use super::AgentRunner;

impl AgentRunner {
    pub(crate) fn clear_pending_status_detail(&self, tab_id: &str, remove_slot: bool) {
        self.status.clear_pending(tab_id, remove_slot);
    }

    pub(super) fn broadcast_tab_updated(&self, tab: TabRecord, remove_status_slot: bool) {
        self.status.broadcast_tab_updated(tab, remove_status_slot);
    }

    pub(super) fn broadcast_tab_status(&self, update: TabStatusUpdate) {
        self.status.broadcast_immediate(update);
    }

    pub(crate) fn persist_session_ref(
        &self,
        tab_id: &str,
        current: &mut Option<AgentSessionRef>,
        kind: &str,
        value: &str,
    ) {
        if let Err(err) = validate_session_id(value) {
            if !value.is_empty() {
                log_warn(&format!(
                    "Ignoring invalid sessionRef from {kind} on tab={tab_id}: {err}"
                ));
            }
            return;
        }
        let already_same = current
            .as_ref()
            .is_some_and(|s| s.kind == kind && s.value == value);
        if already_same {
            return;
        }
        let new_ref = AgentSessionRef {
            kind: kind.to_string(),
            value: value.to_string(),
        };
        *current = Some(new_ref.clone());
        // Persist sessionRef immediately on discovery so restarts mid-turn 1 never lose context (#62).
        if let Some(updated_tab) = self.store.update_tab(
            tab_id,
            TabPatch {
                session_ref: Some(Some(new_ref)),
                ..Default::default()
            },
        ) {
            self.store.flush_nonblocking();
            log_info(&format!(
                "Persisted sessionRef immediately for tab={tab_id} kind={kind} value={value}"
            ));
            self.broadcast_tab_updated(updated_tab, false);
        }
    }

    pub(crate) fn emit_delta(
        &self,
        tab_id: &str,
        msg_arc: &Arc<Mutex<ChatMessage>>,
        text_delta: Option<String>,
        thinking_delta: Option<String>,
        bypass_filters: bool,
    ) {
        let _span = trace::span("turn.emit_delta");
        let msg_id = msg_arc.lock_recovered().id.clone();

        let mut final_text = text_delta;
        if !bypass_filters {
            if let Some(raw_td) = final_text.as_deref() {
                if !raw_td.is_empty() {
                    let (filtered, extracted_summary) =
                        self.turns.filter_text_delta(tab_id, &msg_id, raw_td);
                    if let Some(summary) = extracted_summary {
                        if let Some(updated_tab) = self.store.update_tab(
                            tab_id,
                            TabPatch {
                                task_summary: Some(Some(summary)),
                                ..Default::default()
                            },
                        ) {
                            self.broadcast_tab_updated(updated_tab, false);
                        }
                    }
                    final_text = filtered;
                }
            }
        }

        let has_text = final_text
            .as_deref()
            .map(|s| !s.is_empty())
            .unwrap_or(false);
        let has_think = thinking_delta
            .as_deref()
            .map(|s| !s.is_empty())
            .unwrap_or(false);
        if !has_text && !has_think {
            return;
        }

        let updated_at = now_ms();
        {
            let mut m = lock_or_recover(msg_arc);
            apply_message_delta(
                &mut m,
                final_text.as_deref(),
                thinking_delta.as_deref(),
                updated_at,
            );
        }

        let _pub_guard = self.store.lock_publish();
        let seq = self
            .store
            .append_message_delta(
                tab_id,
                &msg_id,
                final_text.as_deref(),
                thinking_delta.as_deref(),
                updated_at,
            )
            .or_else(|| {
                let snapshot = lock_or_recover(msg_arc).clone();
                self.store.replace_message(tab_id, snapshot)
            });
        if let Some(seq) = seq {
            (self.broadcast)(WsServerEvent::MessageDelta {
                tab_id: tab_id.to_string(),
                seq,
                message_id: msg_id,
                text_delta: final_text.filter(|s| !s.is_empty()),
                thinking_delta: thinking_delta.filter(|s| !s.is_empty()),
            });
        }
    }

    pub(crate) fn upsert_tool_call(
        &self,
        tab_id: &str,
        msg_arc: &Arc<Mutex<ChatMessage>>,
        tool_call: ToolCallItem,
    ) {
        let updated_at = now_ms();
        let wire_summary = tool_call.to_wire_summary();
        let msg_id = {
            let mut m = msg_arc.lock_recovered();
            let msg_id = m.id.clone();
            apply_tool_call_upsert(&mut m, tool_call.clone(), updated_at);
            msg_id
        };
        let _pub_guard = self.store.lock_publish();
        let seq = self
            .store
            .upsert_tool_call(tab_id, &msg_id, tool_call, updated_at)
            .or_else(|| {
                let snapshot = msg_arc.lock_recovered().clone();
                self.store.replace_message(tab_id, snapshot)
            });
        if let Some(seq) = seq {
            (self.broadcast)(WsServerEvent::ToolUpdate {
                tab_id: tab_id.to_string(),
                seq,
                message_id: msg_id,
                tool_call: wire_summary,
            });
        }
    }

    pub(crate) fn find_tool(
        msg_arc: &Arc<Mutex<ChatMessage>>,
        tool_id: &str,
    ) -> Option<ToolCallItem> {
        let m = msg_arc.lock_recovered();
        m.tool_calls.iter().find(|t| t.id == tool_id).cloned()
    }

    pub(crate) fn set_status_detail(&self, tab_id: &str, detail: &str) {
        let Some(update) = self
            .store
            .set_tab_status_detail(tab_id, Some(detail.to_string()))
        else {
            return;
        };
        self.status.emit_status_detail(update);
    }

    pub(crate) fn running_status(&self, tab_id: &str, name: &str, summary: &str) {
        let detail = if summary.is_empty() {
            format!("Running {name}")
        } else {
            format!("Running {name}: {}", truncate(summary, 40))
        };
        self.set_status_detail(tab_id, &detail);
    }

    pub(crate) fn tool_use_started(
        &self,
        tab_id: &str,
        msg_arc: &Arc<Mutex<ChatMessage>>,
        tool_starts: &mut HashMap<String, i64>,
        raw_id: Option<&Value>,
        raw_name: Option<&Value>,
        input_obj: Option<&Value>,
    ) {
        let tool_id = raw_id
            .filter(|v| !v.is_null())
            .map(json_scalar_string)
            .unwrap_or_else(|| format!("tool_{}", rand_hex(4)));
        let name = raw_name
            .filter(|v| !v.is_null())
            .map(json_scalar_string)
            .unwrap_or_else(|| "Tool".to_string());
        tool_starts.insert(tool_id.clone(), now_ms());
        let summary = summarize_tool_input(input_obj);
        self.running_status(tab_id, &name, &summary);
        self.upsert_tool_call(
            tab_id,
            msg_arc,
            ToolCallItem {
                id: tool_id,
                name,
                input_summary: summary,
                input_json: input_obj.filter(|v| !v.is_null()).map(json_pretty),
                output: None,
                status: ToolCallStatus::Running,
                duration_ms: None,
                has_details: false,
            },
        );
    }
}
