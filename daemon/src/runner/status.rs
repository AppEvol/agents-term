//! Throttling and coalescing of per-tab `tab_status` broadcasts.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::protocol::{TabRecord, WsServerEvent};
use crate::store::TabStatusUpdate;
use crate::sys::util::MutexExt;

use super::BroadcastFn;

/// Per-tab minimum interval between progress-only `tab_status` broadcasts (<= 2/s per tab).
pub(crate) const STATUS_DETAIL_THROTTLE: Duration = Duration::from_millis(500);

#[derive(Default)]
struct StatusDetailSlot {
    last_emitted: Option<Instant>,
    pending: Option<TabStatusUpdate>,
    generation: u64,
    timer: Option<tokio::task::JoinHandle<()>>,
}

/// Coalesces high-frequency progress-only `tab_status` updates per tab (leading-edge immediate
/// emit plus a single trailing-edge timer within the throttle window) and cancels pending trailing
/// updates whenever a structural `tab_updated` frame is emitted.
///
/// Lock invariant: `slots` is a leaf lock — never held across `.await` and never held while
/// invoking `broadcast`.
#[derive(Clone)]
pub(super) struct StatusCoalescer {
    slots: Arc<Mutex<HashMap<String, StatusDetailSlot>>>,
    throttle: Duration,
    broadcast: BroadcastFn,
}

impl StatusCoalescer {
    pub(super) fn new(broadcast: BroadcastFn, throttle: Duration) -> Self {
        Self {
            slots: Arc::new(Mutex::new(HashMap::new())),
            throttle,
            broadcast,
        }
    }

    pub(super) fn broadcast_immediate(&self, update: TabStatusUpdate) {
        (self.broadcast)(WsServerEvent::TabStatus {
            tab_id: update.tab_id,
            status: update.status,
            status_detail: update.status_detail,
            updated_at: update.updated_at,
        });
    }

    pub(super) fn clear_pending(&self, tab_id: &str, remove_slot: bool) {
        let mut map = self.slots.lock_recovered();
        if remove_slot {
            if let Some(mut slot) = map.remove(tab_id) {
                slot.generation = slot.generation.wrapping_add(1);
                if let Some(handle) = slot.timer.take() {
                    handle.abort();
                }
            }
        } else if let Some(slot) = map.get_mut(tab_id) {
            slot.generation = slot.generation.wrapping_add(1);
            slot.pending = None;
            if let Some(handle) = slot.timer.take() {
                handle.abort();
            }
            slot.last_emitted = None;
        }
    }

    pub(super) fn broadcast_tab_updated(&self, tab: TabRecord, remove_status_slot: bool) {
        self.clear_pending(&tab.id, remove_status_slot);
        (self.broadcast)(WsServerEvent::TabUpdated { tab });
    }

    pub(super) fn emit_status_detail(&self, update: TabStatusUpdate) {
        if self.throttle.is_zero() {
            self.broadcast_immediate(update);
            return;
        }
        let immediate = {
            let mut map = self.slots.lock_recovered();
            let slot = map.entry(update.tab_id.clone()).or_default();
            let now = Instant::now();
            let remaining = slot
                .last_emitted
                .and_then(|last| {
                    self.throttle
                        .checked_sub(now.saturating_duration_since(last))
                })
                .filter(|d| !d.is_zero());
            if let Some(wait) = remaining {
                let tid = update.tab_id.clone();
                slot.pending = Some(update);
                if slot.timer.is_none() {
                    if let Ok(handle) = tokio::runtime::Handle::try_current() {
                        let generation = slot.generation;
                        let slots = Arc::clone(&self.slots);
                        let broadcast = Arc::clone(&self.broadcast);
                        slot.timer = Some(handle.spawn(async move {
                            tokio::time::sleep(wait).await;
                            let to_send = {
                                let mut map = slots.lock_recovered();
                                match map.get_mut(&tid) {
                                    Some(s) if s.generation == generation => {
                                        s.timer = None;
                                        let pending = s.pending.take();
                                        if pending.is_some() {
                                            s.last_emitted = Some(Instant::now());
                                        }
                                        pending
                                    }
                                    _ => None,
                                }
                            };
                            if let Some(ev) = to_send {
                                (broadcast)(WsServerEvent::TabStatus {
                                    tab_id: ev.tab_id,
                                    status: ev.status,
                                    status_detail: ev.status_detail,
                                    updated_at: ev.updated_at,
                                });
                            }
                        }));
                        None
                    } else {
                        // Sync test without a Tokio runtime: deliver immediately.
                        slot.last_emitted = Some(now);
                        slot.pending.take()
                    }
                } else {
                    None
                }
            } else {
                if let Some(handle) = slot.timer.take() {
                    handle.abort();
                }
                slot.pending = None;
                slot.generation = slot.generation.wrapping_add(1);
                slot.last_emitted = Some(now);
                Some(update)
            }
        };
        if let Some(ev) = immediate {
            self.broadcast_immediate(ev);
        }
    }

    #[cfg(test)]
    pub(super) fn has_slot(&self, tab_id: &str) -> bool {
        self.slots.lock_recovered().contains_key(tab_id)
    }

    #[cfg(test)]
    pub(super) fn has_pending(&self, tab_id: &str) -> bool {
        self.slots
            .lock_recovered()
            .get(tab_id)
            .is_some_and(|s| s.pending.is_some())
    }
}
