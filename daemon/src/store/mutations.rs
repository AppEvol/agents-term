//! [`StateStore`] methods that remember the outcome of each `clientMutationId`, so a request the
//! app retries returns its first result instead of running twice.
//!
//! The bounded per-tab record is `TabMutationDedup` in `tab_messages`.

use crate::protocol::SendMessageResponse;
use crate::sys::util::lock_or_recover;

use super::index::trim_non_empty;
use super::tab_messages::MutationOutcome;
use super::StateStore;

impl StateStore {
    pub fn lookup_mutation(
        &self,
        tab_id: &str,
        client_mutation_id: &str,
    ) -> Option<MutationOutcome> {
        let slot = self.messages.get(tab_id)?;
        let state = lock_or_recover(&slot.state);
        state.mutation_dedup.get(client_mutation_id).cloned()
    }

    /// Resolves a previously recorded `clientMutationId` on `tab_id` into the idempotent
    /// `SendMessageResponse` to return on retry, or `None` if this ID has not been committed.
    pub fn resolve_mutation_send_response(
        &self,
        tab_id: &str,
        client_mutation_id: &str,
    ) -> Option<SendMessageResponse> {
        let idx = lock_or_recover(&self.index);
        let slot = self.messages.get(tab_id)?;
        let state = lock_or_recover(&slot.state);
        let outcome = state.mutation_dedup.get(client_mutation_id)?.clone();
        match outcome {
            MutationOutcome::Turn {
                user_message_id,
                assistant_message_id,
            } => {
                let user_msg = state
                    .find_msg_pos(&user_message_id)
                    .map(|p| state.messages[p].to_wire_summary());
                let assistant_msg = state
                    .find_msg_pos(&assistant_message_id)
                    .map(|p| state.messages[p].to_wire_summary());
                match (user_msg, assistant_msg) {
                    (Some(u), Some(a)) => Some(SendMessageResponse::Immediate {
                        user_message: Box::new(u),
                        assistant_message: Box::new(a),
                    }),
                    _ => Some(SendMessageResponse::NotQueued { queued: false }),
                }
            }
            MutationOutcome::Queued { queued_message_id } => {
                let seq = slot.seq_load();
                let tab = idx.tabs.iter().find(|t| t.id == tab_id);
                let queued = tab.and_then(|t| {
                    t.queued_messages
                        .iter()
                        .find(|q| q.id == queued_message_id)
                        .cloned()
                });
                match (tab, queued) {
                    (Some(t), Some(q)) => {
                        let mut tab_copy = t.clone();
                        tab_copy.seq = seq;
                        Some(SendMessageResponse::Queued {
                            queued: true,
                            queued_message: Box::new(q),
                            tab: Box::new(tab_copy),
                        })
                    }
                    _ => Some(SendMessageResponse::NotQueued { queued: false }),
                }
            }
            MutationOutcome::Removed => Some(SendMessageResponse::NotQueued { queued: false }),
        }
    }

    /// Records or promotes one or more `clientMutationId`s as belonging to a committed turn.
    pub fn record_turn_mutations(
        &self,
        tab_id: &str,
        mutation_ids: &[String],
        user_message_id: &str,
        assistant_message_id: &str,
    ) {
        if mutation_ids.is_empty() {
            return;
        }
        let Some(slot) = self.messages.get(tab_id) else {
            return;
        };
        let mut state = lock_or_recover(&slot.state);
        for mut_id in mutation_ids {
            if let Some(trimmed) = trim_non_empty(Some(mut_id.as_str())) {
                state.mutation_dedup.record(
                    trimmed,
                    MutationOutcome::Turn {
                        user_message_id: user_message_id.to_string(),
                        assistant_message_id: assistant_message_id.to_string(),
                    },
                );
            }
        }
    }

    /// Marks one or more `clientMutationId`s as removed (cancelled before starting a turn).
    pub fn mark_mutations_removed(&self, tab_id: &str, mutation_ids: &[String]) {
        if mutation_ids.is_empty() {
            return;
        }
        let Some(slot) = self.messages.get(tab_id) else {
            return;
        };
        let mut state = lock_or_recover(&slot.state);
        for mut_id in mutation_ids {
            if let Some(trimmed) = trim_non_empty(Some(mut_id.as_str())) {
                state
                    .mutation_dedup
                    .record(trimmed, MutationOutcome::Removed);
            }
        }
    }

    #[cfg(test)]
    pub fn mutation_dedup_len(&self, tab_id: &str) -> usize {
        self.messages
            .get(tab_id)
            .map_or(0, |slot| lock_or_recover(&slot.state).mutation_dedup.len())
    }
}
