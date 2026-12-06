# TLA+ Formal Verification Specs

This directory contains TLA+ specifications and trace-validation models checked by TLC in CI.

## Tab History Sync & Delta Buffering

- **`TabHistorySync.tla`** — Exhaustive protocol model of `TabMessageSyncTracker`, `PendingDeltaBuffer`, and `WorkspaceState` interacting with the daemon's 3-plane WebSocket protocol (`tab_subscribe` / `tab_unsubscribe` <-> FIFO-ordered `tab_sync` + sequenced live-tail frames).
  - **`TabHistorySyncSingleTab.cfg`** — Deep single-tab state-space check (`up_to_date`/`delta`/`reset` `tab_sync`, FIFO-ordered streaming text/thinking deltas, `PendingDeltaBuffer` throttling, background unsubscribe/resubscribe, disconnect/reconnect, tab deletion).
  - **`TabHistorySyncMultiTab.cfg`** — Multi-tab interaction check with tab symmetry (`Permutations(Tabs)`), covering unsubscribed background-tab silence, rapid A → B → A tab switching (`syncId` filtering), selected-tab deletion fallback, and reconnect snapshots.
- **`TabHistorySyncTrace.tla` + `TabHistorySyncTrace.cfg`** — Trace validator run by `TabHistorySyncVerificationTest` (`android/app/src/test/java/com/appevol/agentsterm/sync/TabHistorySyncVerificationTest.kt`). The JUnit test drives the real Kotlin `AgentsTermRepository`, emits a `TraceData.tla` module of observed state transitions across adversarial and 25 seeded randomized interleavings, and invokes TLC to verify every real execution step against the protocol invariants.

## Running Locally

```sh
# Exhaustive TLC model checks (downloads and SHA-256 verifies pinned tla2tools.jar on first use)
scripts/run-tla-checks.sh

# Real Kotlin execution + TLC trace validation
ANDROID_HOME=/opt/android-sdk gradle :app:testDebugUnitTest --tests '*TabHistorySyncVerificationTest*'
```
