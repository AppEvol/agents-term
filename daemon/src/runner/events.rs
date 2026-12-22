//! Applies updates from a running turn to the store and broadcasts them to clients: text deltas,
//! tool calls, status details, and session references.
//!
//! Harness parsers reach these methods through [`crate::harnesses::turn::TurnSink`].

use serde_json::Value;
use std::collections::HashMap;

use crate::harnesses::turn::validate_session_id;
use crate::protocol::{
    AgentSessionRef, TabPatch, TabRecord, ToolCallItem, ToolCallStatus, WsServerEvent,
};
use crate::store::TabStatusUpdate;
use crate::sys::log::{log_info, log_warn};
use crate::sys::trace;
use crate::sys::util::{
    json_pretty, json_scalar_string, now_ms, rand_hex, summarize_tool_input, truncate,
};

use super::AgentRunner;

impl AgentRunner {
    /// Returns `true` when `msg_id` still exists in `tab_id` and has not been superseded by a
    /// newer active turn (for example after an edit-and-restart truncated this turn).
    pub(crate) fn is_message_current_for_tab(&self, tab_id: &str, msg_id: &str) -> bool {
        if self.store.get_message(tab_id, msg_id).is_none() {
            return false;
        }
        self.turns
            .active_message_id(tab_id)
            .is_none_or(|active_id| active_id == msg_id)
    }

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
        msg_id: &str,
        text_delta: Option<String>,
        thinking_delta: Option<String>,
        bypass_filters: bool,
    ) {
        let _span = trace::span("turn.emit_delta");

        let mut final_text = text_delta;
        if !bypass_filters {
            if let Some(raw_td) = final_text.as_deref() {
                if !raw_td.is_empty() {
                    let (filtered, extracted_summary) =
                        self.turns.filter_text_delta(tab_id, msg_id, raw_td);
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
        let Some(tab_pub) = self.store.tab_publish_lock(tab_id) else {
            return;
        };
        let _pub_guard = tab_pub.lock();
        if let Some(seq) = self.store.append_message_delta(
            tab_id,
            msg_id,
            final_text.as_deref(),
            thinking_delta.as_deref(),
            updated_at,
        ) {
            (self.broadcast)(WsServerEvent::MessageDelta {
                tab_id: tab_id.to_string(),
                seq,
                message_id: msg_id.to_string(),
                text_delta: final_text.filter(|s| !s.is_empty()),
                thinking_delta: thinking_delta.filter(|s| !s.is_empty()),
            });
        }
    }

    pub(crate) fn upsert_tool_call(&self, tab_id: &str, msg_id: &str, mut tool_call: ToolCallItem) {
        if tool_call.status == ToolCallStatus::Error && self.turns.is_interrupted(tab_id, msg_id) {
            tool_call.status = ToolCallStatus::Stopped;
        }
        let updated_at = now_ms();
        let wire_summary = tool_call.to_wire_summary();
        let Some(tab_pub) = self.store.tab_publish_lock(tab_id) else {
            return;
        };
        let _pub_guard = tab_pub.lock();
        if let Some(seq) = self
            .store
            .upsert_tool_call(tab_id, msg_id, tool_call, updated_at)
        {
            (self.broadcast)(WsServerEvent::ToolUpdate {
                tab_id: tab_id.to_string(),
                seq,
                message_id: msg_id.to_string(),
                tool_call: wire_summary,
            });
        }
    }

    pub(crate) fn find_tool(
        &self,
        tab_id: &str,
        msg_id: &str,
        tool_id: &str,
    ) -> Option<ToolCallItem> {
        self.store.get_tool_call(tab_id, msg_id, tool_id)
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
        msg_id: &str,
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
            msg_id,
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
