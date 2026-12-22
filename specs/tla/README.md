# TLA+ Formal Verification Specs

This directory contains TLA+ specifications and trace-validation models checked by TLC in CI.

## Tab History Sync & Delta Buffering

- **`TabHistorySync.tla`** — Exhaustive protocol model of `TabMessageSyncTracker`, `PendingDeltaBuffer`, and `WorkspaceState` interacting with the daemon's 3-plane WebSocket protocol (`tab_subscribe` / `tab_unsubscribe` <-> FIFO-ordered `tab_sync` + sequenced live-tail frames) and finished-tab safety (`NeverFinishedWhenSyncUnclear`, `ActiveNeverFinishedWhileWorking`).
  - **`TabHistorySyncSingleTab.cfg`** — Deep single-tab state-space check (`up_to_date`/`delta`/`reset` `tab_sync`, FIFO-ordered streaming text/thinking deltas, `PendingDeltaBuffer` throttling, background unsubscribe/resubscribe, disconnect/reconnect, tab deletion).
  - **`TabHistorySyncMultiTab.cfg`** — Multi-tab interaction check with tab symmetry (`Permutations(Tabs)`), covering unsubscribed background-tab silence, rapid A → B → A tab switching (`syncId` filtering), selected-tab deletion fallback, and reconnect snapshots.
- **`TabHistorySyncTrace.tla` + `TabHistorySyncTrace.cfg`** — Trace validator run by `TabHistorySyncVerificationTest` (`android/core/sync/src/test/java/com/appevol/agentsterm/sync/TabHistorySyncVerificationTest.kt`). The JUnit test drives the real Kotlin `AgentsTermRepository`, emits a `TraceData.tla` module of observed state transitions across adversarial and 25 seeded randomized interleavings, and invokes TLC to verify every real execution step against the protocol invariants.

## Turn Queue & Optimistic Send Reconciliation

- **`OptimisticSendQueue.tla` + `OptimisticSendQueue.cfg`** — Exhaustive protocol model of `OutgoingPromptController`, `WorkspaceStore`, `PendingOutgoingMessage`, and daemon turn-queue/dedup reconciliation (`daemon/src/runner/control.rs`, `daemon/src/runner/queue.rs`, `daemon/src/store/tab_messages.rs`). Checks 3-mutation symmetry (`Mutations = {m1, m2, m3}`) across HTTP-vs-WS races, `MESSAGE` ↔ `QUEUE` target shifts, interrupt-with-prompt (`processQueue`), multi-prompt queue merges (`mergedClientMutationIds`), stale HTTP tab-snapshot filtering, post-commit network timeouts, idempotent manual retries, and finished-state safety (`ServerMutationDedup`, `ServerNeverDoneWhileWorkingOrQueued`, `NoDuplicateVisibleMutation`, `ConfirmedNeverRegressesToFailed`, `ClientMsgsSubsetOfServer`, `NeverFinishedWhileWorkingOrPending`, `SettledConvergence`).
- **`OptimisticSendQueueTrace.tla` + `OptimisticSendQueueTrace.cfg`** — Trace validator run by `OptimisticSendVerificationTest` (`android/core/sync/src/test/java/com/appevol/agentsterm/sync/OptimisticSendVerificationTest.kt`) across adversarial races and 25 seeded randomized HTTP/WS interleavings.

## Running Locally

```sh
# Exhaustive TLC model checks (downloads and SHA-256 verifies pinned tla2tools.jar on first use)
scripts/run-tla-checks.sh

# Real Kotlin execution + TLC trace validation
ANDROID_HOME=/opt/android-sdk gradle :core-sync:testDebugUnitTest \
  --tests '*TabHistorySyncVerificationTest*' \
  --tests '*OptimisticSendVerificationTest*'
```
