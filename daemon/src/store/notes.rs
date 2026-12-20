//! Attached persistent-note helpers on [`StateStore`].

use std::collections::HashSet;

use crate::protocol::TabRecord;
use crate::sys::config::is_safe_note_id;
use crate::sys::util::{lock_or_recover, now_ms};

use super::StateStore;

impl StateStore {
    /// Returns the set of currently open tab IDs (used to reconcile reminder locks on startup).
    pub fn open_tab_ids(&self) -> HashSet<String> {
        lock_or_recover(&self.index)
            .tabs
            .iter()
            .map(|t| t.id.clone())
            .collect()
    }

    /// Appends one or more unique persistent note IDs to an open non-shell tab's `attached_note_ids`.
    /// Returns `None` if the tab does not exist or is a shell tab.
    pub fn attach_notes_to_tab(&self, tab_id: &str, note_ids: &[String]) -> Option<TabRecord> {
        let (mut updated, changed) = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
            if tab.is_shell() {
                return None;
            }
            let mut changed = false;
            for raw in note_ids {
                let id = raw.trim();
                if is_safe_note_id(id) && !tab.attached_note_ids.iter().any(|cur| cur == id) {
                    tab.attached_note_ids.push(id.to_string());
                    changed = true;
                }
            }
            if changed {
                tab.updated_at = now_ms();
                let cloned = tab.clone();
                idx.mark_index_dirty();
                (cloned, true)
            } else {
                (tab.clone(), false)
            }
        };
        self.messages.hydrate_tab_seq(&mut updated);
        if changed {
            self.schedule_save();
        }
        Some(updated)
    }

    /// Removes a single persistent note ID from an open tab's `attached_note_ids`.
    pub fn detach_note_from_tab(&self, tab_id: &str, note_id: &str) -> Option<TabRecord> {
        let (mut updated, changed) = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
            let before = tab.attached_note_ids.len();
            tab.attached_note_ids.retain(|cur| cur != note_id);
            if tab.attached_note_ids.len() != before {
                tab.updated_at = now_ms();
                let cloned = tab.clone();
                idx.mark_index_dirty();
                (cloned, true)
            } else {
                (tab.clone(), false)
            }
        };
        self.messages.hydrate_tab_seq(&mut updated);
        if changed {
            self.schedule_save();
        }
        Some(updated)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::TabPatch;

    #[test]
    fn attached_notes_lifecycle_and_revive_clears_notes() {
        let root = crate::sys::util::TempDirGuard::new("agentsterm-tab-notes");
        let cwd = root.to_string_lossy().to_string();
        let store = StateStore::open_in(root.0.clone());

        let agent_tab = store
            .create_tab("claude", Some("Agent"), Some(&cwd), None, None, None, None)
            .expect("create agent tab");
        let shell_tab = store
            .create_tab("shell", Some("Shell"), Some(&cwd), None, None, None, None)
            .expect("create shell tab");

        let open_ids = store.open_tab_ids();
        assert!(open_ids.contains(&agent_tab.id));
        assert!(open_ids.contains(&shell_tab.id));

        // Shell tabs cannot attach notes.
        assert!(store
            .attach_notes_to_tab(&shell_tab.id, &["note_a1b2".to_string()])
            .is_none());
        let patched_shell = store
            .update_tab(
                &shell_tab.id,
                TabPatch {
                    attached_note_ids: Some(vec!["note_a1b2".to_string()]),
                    ..Default::default()
                },
            )
            .expect("patch shell tab");
        assert!(patched_shell.attached_note_ids.is_empty());

        // Attach deduplicates and filters unsafe note IDs.
        let updated = store
            .attach_notes_to_tab(
                &agent_tab.id,
                &[
                    "note_0123abcd".to_string(),
                    "../bad".to_string(),
                    "note_0123abcd".to_string(),
                    "note_deadbeef".to_string(),
                ],
            )
            .expect("attach notes");
        assert_eq!(
            updated.attached_note_ids,
            vec!["note_0123abcd".to_string(), "note_deadbeef".to_string()]
        );

        // Detach removes a single note.
        let detached = store
            .detach_note_from_tab(&agent_tab.id, "note_0123abcd")
            .expect("detach note");
        assert_eq!(
            detached.attached_note_ids,
            vec!["note_deadbeef".to_string()]
        );

        // Closing the tab archives it and strips attached_note_ids; reviving stays empty.
        assert!(store.delete_tab(&agent_tab.id).is_some());
        assert!(!store.open_tab_ids().contains(&agent_tab.id));
        let revived = store.revive_tab(&agent_tab.id).expect("revive tab");
        assert!(revived.attached_note_ids.is_empty());
    }
}
