# AgentsTerm Architecture

This document records the repository layout, core architectural principles, and target filesystem layout for the AgentsTerm VM environment.

> **Guiding Principle:** Specific filenames, subfolder layouts, and serialization formats below may evolve over time. What stays constant is the core goal: **consolidate all AgentsTerm-related files and data on the VM under a single folder (`$HOME/.agents-term/`), with a clear layout convention and an explicit protocol for reading, writing, and modifying them.**

## High-Level Topology

```text
Android App ──HTTP/WS (Tailscale)──▶ agentsterm-daemon (Rust) ──spawns──▶ Coding Agents / Shell
                                              ▲
                                              │ localhost HTTP
                                     agents_term_app_cli (read/control bridge)
```

- **Android client (`android/`):** Connects over Tailscale to the VM daemon via REST + WebSocket using bearer token authentication. Includes an opt-in interactive PTY terminal backed by `libghostty-vt` (see [Interactive PTY Architecture](pty-architecture.md)).
- **VM daemon (`daemon/`):** Single static Rust binary (`agentsterm-daemon`) that owns tab lifecycle, message persistence, agent process execution, interactive Linux PTY sessions, the [virtual desktop](virtual-desktop.md), uploaded debug dumps, and the app-inspection/control bridge.
- **VM CLI (`agents_term_app_cli`):** Symlink to `agentsterm-daemon` (dispatched via `argv[0]`) so agents running on the VM can inspect or drive the connected Android app through the daemon without duplicating binaries.

---

## Repository Folder Structure

Top-level directories separate runtime code, cross-component contracts and formal specs, end-to-end harnesses, CI/test infrastructure, configuration, and documentation:

```text
.
├── android/                  # Multi-module Android client (Gradle + Kotlin + Jetpack Compose)
│   ├── app/                  # :app — screens, MainViewModel, connect/SSH setup, settings storage, app inspection, updates, E2E tests
│   ├── core/                 # Reusable Kotlin/Android library modules
│   │   ├── attachments/      # :core-attachments — image/file attachment preparation, upload and VM inline images
│   │   ├── data/             # :core-data — generated wire models, WorkspaceStore, streaming delta buffer, UI tree model
│   │   ├── markdown/         # :core-markdown — CommonMark + TeX parsing and incremental streaming state (no UI)
│   │   ├── sync/             # :core-sync — AgentsTermRepository, REST/WebSocket client, reconnect, tab history sync
│   │   ├── terminal/         # :core-terminal — PTY terminal frame model, decoder, constants, link detection
│   │   ├── testing/          # :core-testing — shared unit-test helpers
│   │   ├── trace/            # :core-trace — `appTrace` Perfetto sections
│   │   └── ui/               # :core-ui — themes, themed controls, icons, fonts
│   ├── ui/
│   │   └── markdown/         # :ui-markdown — Compose rendering of parsed Markdown, tables, code and math; Markdown goldens
│   ├── feature/              # Self-contained features used by :app
│   │   ├── desktop/          # :feature-desktop — virtual desktop stream and viewer
│   │   ├── reminders/        # :feature-reminders — notes, reminders and alarms
│   │   └── terminal/         # :feature-terminal — PTY sessions, libghostty-vt JNI bridge, terminal UI
│   ├── benchmarks/           # Jetpack performance benchmarks
│   │   ├── micro/            # :microbenchmark — core-markdown & core-data microbenchmarks
│   │   └── macro/            # :macrobenchmark — macrobenchmarks & Baseline Profile generator
│   ├── release-e2e/          # :release-e2e — self-instrumenting UiAutomator helper for R8 release APK E2E
│   └── build-logic/          # Included Gradle build for shared Android convention plugins & build tasks
├── daemon/                   # Static Rust VM daemon (`agentsterm-daemon`), benchmarks, cargo-fuzz, & POSIX installer
│   ├── src/
│   │   ├── phone_bridge.rs   # PhoneBridge: relays `agents_term_app_cli` commands to the connected phone
│   │   ├── cli/              # Subcommand dispatch; `cli/app/` is `agents_term_app_cli`
│   │   ├── content/          # Attachments, HTML artifacts, inline images, replies, skills
│   │   ├── desktop/          # Virtual desktop processes and RFB client
│   │   ├── harnesses/        # What differs per agent CLI (`agy`, `claude`, `codex`): arguments, output parsing, models, usage, sign-in
│   │   ├── protocol/         # Wire types, and the generator for the Kotlin models and fixtures
│   │   ├── pty/              # Interactive PTY sessions; `shell.rs` is the command-mode persistent shell
│   │   ├── reminders/        # Notes & reminders store, schedules, conflicts, CLI
│   │   ├── runner/           # Runs turns: `control.rs` (submit, edit, interrupt, shutdown), `queue.rs` (queued prompts), `lifecycle.rs` (start, finalize), `harness_process.rs` (agent CLI process), `prompt.rs` (system prompt)
│   │   ├── server/           # axum HTTP/WebSocket server; REST handlers in `routes/`
│   │   ├── store/            # Tab state: `tabs.rs`, `messages.rs`, `mutations.rs` (send dedup), `queue.rs`, `message_loader.rs` (startup load & recovery), `persistence.rs`
│   │   ├── sys/              # Paths & config, logging, tracing, service install, working-directory checks, utilities
│   │   ├── update/           # Self-update, verification, rollback
│   │   └── bench_support/    # Entry points for `daemon/benches/`
│   ├── benches/              # Micro/stress benchmarks (`streaming_perf`, `tab_status_broadcast`, `runtime_blocking`, `ui_tree_perf`)
│   ├── fuzz/                 # Standalone `cargo-fuzz` libFuzzer + ASan targets and seed corpus
│   ├── installer/            # POSIX shell installer (`install.sh`) and its Python unit tests
│   └── tests/                # Integration (`daemon_integration/`), CLI, self-update, soak, security, & corpus replay tests
├── contracts/                # Shared cross-language wire contracts (`wire-v1/` JSON fixtures generated from the daemon's Rust types, verified by app & daemon)
├── specs/                    # Formal verification specs (`tla/` TLA+ protocol models, `anneal/` Lean 4 proofs of pure daemon logic)
├── e2e/                      # End-to-end test harnesses outside Android (`docker-vm/` 7-distro VM & `release-apk/` R8 E2E)
├── infra/                    # Stdlib-only Python 3 CLI (`python3 -m infra`) for CI automation, retries, & reporting
├── scripts/                  # Executable shell scripts, git hooks, and standalone non-infra Python helpers
├── config/                   # Shared tool configuration (Allure, detekt, dependency rules, file-size ratchets, Compose stability)
├── expected_golden_themes/   # Theme design mockups to aim for; not test goldens (those are in `src/test/snapshots/`)
├── artifact-viewer/          # Self-contained static HTML artifact viewer deployed to GitHub Pages (`/view/`)
└── docs/                     # Architecture, testing, API, PTY, development, live-debugging, and feature logs
```

- **Why `specs/tla/` stays at the repository root next to `contracts/`:** Both `contracts/` and `specs/` express cross-component protocol truths that govern interactions between the Android client (`android/`) and the Rust VM daemon (`daemon/`). Keeping `specs/tla/` at the root alongside `contracts/` makes formal protocol invariants a first-class, language-neutral specification rather than burying them under a single client or server directory, while allowing both the standalone TLC CI job (`scripts/run-tla-checks.sh`) and Kotlin trace validation (`TabHistorySyncVerificationTest`) to reference one canonical path.
- **Root configuration files:** Gradle build root (`build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`), `VERSION` (single source of truth for app/daemon release series), `rust-toolchain.toml`, `pyproject.toml`, `.editorconfig`, `install_deps.sh`, and `AGENTS.md`.

---

### Commonly Confused Names

- **`PhoneBridge` vs `AppState` (daemon):** `phone_bridge.rs` relays inspection and control commands to the phone. `AppState` in `server/mod.rs` is the server's shared state, passed to every route.
- **`harnesses/` vs `runner/harness_process.rs`:** the first defines each agent CLI, the second spawns and streams whichever CLI a turn uses. Change one agent's behavior in `harnesses/<agent>/`.
- **`runner/queue.rs` vs `store/queue.rs`:** the first decides when queued prompts run, the second edits the stored queue. Submit and interrupt are in `runner/control.rs`.
- **`runner/shell.rs` vs `pty/shell.rs` vs `pty/mod.rs`:** turns of command-mode shell tabs, the persistent shell process they use, and interactive PTY terminals.
- **`server/ws.rs` vs `server/pty_ws.rs` vs `server/desktop_ws.rs`:** the workspace/chat, terminal and desktop sockets. `protocol/ws.rs` holds the message types.
- **Notes vs reminders:** one feature. The app shows "Notes"; the code, API and CLI say `reminder`. `store/notes.rs` only tracks which notes are attached to a tab.
- **`:core-markdown` vs `:ui-markdown`:** package `com.appevol.agentsterm.markdown` parses, `com.appevol.agentsterm.ui.markdown` draws.
- **`:core-terminal` vs `:feature-terminal`:** package `terminal.model` is the frame model; `terminal` and `ui.terminal` are the sessions, JNI bridge and UI. The JNI function names contain `GhosttyVtNative`'s package, so it cannot move freely.
- **`data.debug` and `data.settings` vs `debug` and `storage`:** interfaces and models in `:core-data`, and their implementations in `:app`.
- **Two TeX pipelines:** `UnicodeMathRenderer` and `UnicodeMathLayout` turn math into Unicode text (inline math and fallbacks). `TexMathAstParser` builds a `MathNode` tree that `MathLayoutEngine` (`:ui-markdown`) measures and draws (display equations).
- **`WorkspaceStore` vs `WorkspaceState`:** the live store behind the UI, and an immutable snapshot for diagnostics, tests and benchmarks.

---

## Unified VM Directory (`$HOME/.agents-term/`)

> **Status:** Implemented in [#94](https://github.com/AppEvol/agents-term/issues/94), replacing the legacy split across `~/.config/herdr-mobile/`, `~/.local/bin/`, `/tmp/`, and monolithic `state.json`.

All binaries, configuration, persistent state, logs, debug dumps, and temporary files owned by AgentsTerm on the VM live under a single root directory:

- **Default root:** `$HOME/.agents-term/` (mode `0700`)
- **Override:** `AGENTSTERM_HOME` environment variable (defaults to `$HOME/.agents-term`). Using a dedicated override allows tests and scratch daemon instances to run in isolation (`AGENTSTERM_HOME=$(mktemp -d)`) without overriding `HOME` and breaking discovery of user-owned CLI configs and credentials.

### Target Layout

```text
$HOME/.agents-term/                # mode 0700 (owner-only)
├── bin/
│   ├── agentsterm-daemon          # static Rust binary (0755)
│   └── agents_term_app_cli        # symlink -> agentsterm-daemon
├── config.json                    # mode 0600 — bearer token, bind host, port
├── daemon.lock                    # exclusive flock held by the running daemon
├── daemon.pid                     # PID file (detached mode)
├── daemon.log                     # daemon stdout/stderr (detached mode, size-capped/rotated)
├── live-debugging.md              # mode 0644 — embedded agent guide kept in sync by daemon
├── docs/                          # mode 0700 — embedded agent reference guides kept in sync by daemon
│   ├── agents_debugging_tips.md   # mode 0644 — tab lookup & debugging tips
│   └── reminders.md               # mode 0644 — Notes & Reminders CLI and schedule schema guide
├── reminders/                     # mode 0700 — persistent Keep-style notes, schedules & media
│   ├── notes.jsonl                # mode 0600 — atomic snapshot: 1 compact JSON object per note/reminder
│   └── media/                     # mode 0700 — reminder-owned images & HTML artifacts (med_<id>.*, 0600)
├── debug-dumps/                   # mode 0700 — uploaded Android debug bundles
│   ├── <timestamp>_<dumpId>/
│   └── latest -> <timestamp>_<dumpId>
├── desktop/                       # mode 0700 — virtual desktop (present once it has been started)
│   ├── Xauthority                 # mode 0600 — X cookie of the running display
│   ├── rfb.sock                   # mode 0600 — viewer socket of the running display
│   └── chrome-profile/            # persistent profile of the desktop's browser
├── traces/                        # Perfetto traces saved by `agentsterm-daemon trace start`
├── tmp/                           # ephemeral CLI outputs (e.g. default screenshots) & staging
└── agents_tabs/                   # mode 0700 — tab index & per-tab state
    ├── workspace.json             # schemaVersion, activeTabId
    ├── tabs.jsonl                 # current snapshot: 1 compact JSON object per open/closed tab
    └── <tab_id>/                  # per-tab folder; removed when closed tab expires
        ├── messages.jsonl         # append-only normalized AgentsTerm chat history for this tab (upsert by id)
        ├── attachments/           # mode 0700 — images sent from the app (att_<id>.<ext>, 0600)
        ├── artifacts/             # mode 0700 — HTML artifacts (art_<id>.html + art_<id>.json, 0600)
        └── raw.jsonl              # optional raw CLI stdout/stderr stream & trajectory metadata
```

### Why This Structure

1. **No VM disk litter:** Everything owned by AgentsTerm is contained in one hidden directory (which the app's folder picker already hides because it skips dotfiles).
2. **Clean `PATH` separation:** Keeping executables in `$HOME/.agents-term/bin/` lets the daemon prepend that directory to `PATH` for spawned agents without exposing config or state files on `PATH`.
3. **Single binary footprint:** `agents_term_app_cli` stays a symlink to `agentsterm-daemon` rather than a second copy of the binary.
4. **Fast inspection and debugging:** Agents and humans can inspect workspace state, active/archived tabs, logs, and phone debug dumps from one predictable location.
5. **Single source of truth for paths:** Daemon code, default system prompts, `docs/live-debugging.md`, and Android bootstrap/UI strings all reference `$HOME/.agents-term/` directly.

### Intentional External Exceptions

Two categories stay outside `$HOME/.agents-term/`:

- **Systemd user unit (`~/.config/systemd/user/`):** `systemd --user` requires unit files in its standard XDG directory; the unit's `ExecStart` points to `$HOME/.agents-term/bin/agentsterm-daemon`.
- **External agent CLI native directories (`~/.gemini/`, `~/.claude/`, `~/.codex/`):** AgentsTerm must **not** relocate or override the underlying agent CLIs' home/config directories, as doing so breaks user authentication, global rules, skills, MCP server configs, and model caches.

---

## Single-Writer Ownership & Access Model

### Core Invariant

**Only `agentsterm-daemon` writes to `$HOME/.agents-term/`.**

Agents running inside tabs—and CLI tools they invoke—treat `$HOME/.agents-term/` as **read/execute-only**. Any state change (updating tab metadata, uploading a debug dump, etc.) goes through the daemon's HTTP API so concurrent agents never race on files or corrupt state.

The one exception is `desktop/chrome-profile/`: the desktop's browser, a child of the daemon, writes its own profile there (see [Virtual Desktop](virtual-desktop.md)). Nothing else reads or writes it.

### Why Architectural Enforcement (Not OS Sandboxing)

`agentsterm-daemon` and the coding agents it spawns run under the **same Linux user (UID)** so that:

- Zero-root SSH bootstrap and `systemd --user` work without `sudo`.
- Agents retain normal access to user repositories, SSH keys, git config, and CLI credentials.

Under a single UID, POSIX mode bits (such as `chmod 0500`) cannot enforce a hard boundary against same-UID child processes (and would block the daemon itself), while user/mount-namespace read-only bind mounts break setuid tools like `sudo` inside agent tabs and fail on restricted kernels.

Instead, single-writer integrity is enforced through concrete engineering invariants:

1. **Daemon-only writes in code:** No CLI subcommand or helper may write to `$HOME/.agents-term/`. In particular, `agents_term_app_cli`, `agentsterm-daemon artifact`, and `agentsterm-daemon reminder` must use read-only config loading and never create or rewrite `config.json` or state files directly.
2. **Exclusive daemon lock (`daemon.lock`):** The daemon acquires an exclusive `flock` on `$HOME/.agents-term/daemon.lock` on startup so two daemon processes cannot write concurrently to the same state directory.
3. **Collision-free atomic writes:** All file updates write to a uniquely named temporary file in the same directory (including a per-write counter/nonce, not just PID), `fsync`, and atomically `rename` into place.
4. **Owner-only permissions:** `$HOME/.agents-term/` and sensitive subdirectories use `0700`, and `config.json` / state files use `0600`, isolating data from other OS users on the VM.
5. **Explicit agent instructions:** Default agent guidance instructs agents never to modify files under `$HOME/.agents-term/` directly.

### Security Scope Note

Because `agents_term_app_cli` reads the bearer token from `config.json`, agents with read access to `$HOME/.agents-term/` can authenticate to the daemon API. Single-writer filesystem ownership is designed to prevent concurrent file corruption and state races—not to act as an API privilege boundary. If finer-grained agent authorization is needed later, it should be introduced via scoped daemon tokens rather than filesystem permissions.

---

## Tab State & Per-Tab Storage (`agents_tabs/`)

### Motivation

Previously, all open tabs, recently closed tabs (up to 50 retained for 24 hours), and every tab's full message history lived in one monolithic `state.json` that was serialized and rewritten atomically on every debounced 250 ms save. Splitting tab metadata from per-tab histories eliminates full-workspace rewrite amplification during streaming and makes individual tabs trivial to inspect or prune.

### File Responsibilities

- **`agents_tabs/workspace.json`:** Minimal workspace-level metadata (`schemaVersion`, `activeTabId`).
- **`agents_tabs/tabs.jsonl`:** Current-state snapshot containing one compact JSON object per active or recently archived tab:
  - Always written atomically as a complete snapshot (not an unbounded append-only event log), so tools like `grep` and `jq` see exact current state without replay or compaction.
  - Distinguishes active and archived tabs explicitly (`state: "open" | "closed"`, `closedAt`).
  - Carries compact, high-value metadata (`id`, `title`, `agent`, `cwd`, `status`, `statusDetail`, `taskSummary`, `sessionRef`, timestamps) and stays extensible for structured task/lifecycle and cross-tab awareness fields ([#30](https://github.com/AppEvol/agents-term/issues/30)).
- **`agents_tabs/<tab_id>/`:** Per-tab directory holding heavy data isolated from the index:
  - `messages.jsonl` — Append-only normalized AgentsTerm chat history for that tab (one compact `ChatMessage` JSON object per line, upsert-by-`id` on load with automatic atomic compaction). Stores message pin state (`pinned`, `pinnedAt`) and structured reply references (`replyTo: {messageId, role, preview}`) alongside message text, thinking, tools, usage, attachments, skills, and artifacts. Streaming checkpoints append only dirty messages instead of rewriting the full history, and turn finalization mutates the canonical stored message in place (`update_message`), automatically preserving pin and artifact updates applied while an assistant turn is still streaming; legacy v1 `messages.json` files are migrated atomically on startup.
  - Optional diagnostic/trajectory artifacts (e.g., raw CLI stdout/stderr stream logs and references to the underlying CLI's native session/trajectory via `sessionRef`).
  - **Lifecycle pruning:** When a closed tab ages past retention (24 hours or >50 archived tabs), deleting `agents_tabs/<tab_id>/` reclaims all of its storage in one operation.

---

## Chat Message Actions, Replies & Pinned Messages

Long-pressing any message in the Android chat feed opens a Signal-style full-screen overlay (`ChatMessageActionOverlay`) that dims the chat and shows the message as the chat draws it (rendered Markdown under the agent's name, or the user's bubble) above a floating action menu: a row of quick actions (**Reply**, **Copy**, **Forward**, **Pin / Unpin**) over a list (**Select text**, **Select**, **Info**):

- **Zero hot-path overhead:** A single `LazyColumn`-level pointer detector (`chatFeedLongPressToSelect`) hit-tests visible items against the atomic `ChatFeedSnapshot`. During normal scrolling and streaming, `ChatFeedDecoratedItem` is bypassed completely (no extra wrapper composables), jump/highlight `LaunchedEffect`s stay unmounted when idle, `ChatPinnedBanner` and `ComposerReplyBanner` compose only when active, and `TabDraftRegistry` is `@Stable` so chrome updates do not churn chat action lambdas.
- **Structured replies (`daemon/src/content/replies.rs`):** Replying attaches a `replyToMessageId` to `POST /api/tabs/:id/messages` or `/interrupt` (agent tabs only; shell tabs reject it with `400`). The daemon validates that the referenced message belongs to the tab, persists a compact `MessageReplyRef` snapshot on `ChatMessage` / `QueuedMessage` (shown as a tappable quote card inside user message bubbles), and prepends a bounded `<reply_to>` excerpt to the agent CLI prompt while keeping visible chat text clean.
- **Server-persisted pinning & cross-page jump:** `PATCH /api/tabs/:id/messages/:messageId` updates `pinned`/`pinnedAt` and broadcasts `message_updated`. Paginated history responses (`GET /api/tabs/:id/messages`, `tab_sync`, `revive`) include `pinnedMessages` summaries across all pages so the top pinned banner and **Pinned messages** sheet stay complete even for older unloaded pages; tapping a pinned item or reply quote automatically loads older pages until the target message is scrolled into view and briefly highlighted. HTTP pin responses reconcile through `WorkspaceStore.applyMessagePinState`, updating only pin fields without clobbering newer WebSocket streaming deltas.
- **Forward, Select text, Select, and Info:** **Forward** opens `ChatForwardSheet` to prefill/append any open non-PTY tab's composer draft or share via Android `ACTION_SEND`. **Select text** opens the on-demand `ChatMessageSelectionSheet` for partial selection; **Select** enters multi-message selection mode (checkboxes, Select all / Clear all, Back dismissal, bulk Copy & Forward). **Info** opens `ChatMessageInfoSheet` with sender, status, local timestamps, copyable message ID, model/permission/exit/duration/token/cost metadata, content stats, attachments/tools/skills/artifacts, reply preview, and error details.

---

## CI

GitHub Actions orchestration is split into three clean layers with strict ownership:

1. **`.github/` — Declarative orchestration only:**
   - Three top-level workflows split verification, publishing, and continuous benchmarking while keeping branch-protection required checks top-level (delegating steps to composite actions) and calling reusable workflows (`_verification-and-tooling.yml`, `_daemon.yml`, `_android-benchmarks.yml`, `_pages.yml`, `_release.yml`): [`.github/workflows/batch_submit_queue.yml`](https://github.com/AppEvol/agents-term/blob/main/.github/workflows/batch_submit_queue.yml) (`pull_request` `static-checks` only, full `merge_group` verification), [`.github/workflows/main_release.yml`](https://github.com/AppEvol/agents-term/blob/main/.github/workflows/main_release.yml) (`push` to `main`, daily `schedule`), and [`.github/workflows/main_benchmarks.yml`](https://github.com/AppEvol/agents-term/blob/main/.github/workflows/main_benchmarks.yml) (`push` to `main` on Android paths, 3x daily `schedule`).
   - `.github/actions/` holds reusable composite actions shared across workflows (`setup-python`, `setup-android`, `cache-cargo`, `setup-rust`, `setup-rust-fuzz`, `run-static-checks`, `rust-daemon-build-and-test`, `android-build-and-unit`, `run-android-emulator`, `android-emulator-suite`, `deploy-pages`).
2. **`infra/` — Stdlib-only Python 3 package & unified CLI (`python3 -m infra <subcommand>`) organized by domain:**
   - `infra/cli.py` & `infra/__main__.py` — Single uniform CLI registry dispatching policy, release, runner, and reporting subcommands.
   - `infra/github.py`, `infra/process.py`, `infra/retry.py` — Shared GitHub Actions I/O & artifact polling (`wait-artifact`), streaming subprocess execution with `flock` serialization, and isolated-retry policy (two consecutive isolated passes within five retries to recover).
   - `infra/policy/` — Change-aware daemon/docs detection (`change_check.py`) and the `All Required CI Checks` merge gate (`ci_gate.py`).
   - `infra/release/` — `VERSION` parsing & official-series checks (`version.py`), static musl daemon builds (`build_daemon.py`), Android lint/unit/release APK builds (`build_android.py`), release APK signature/manifest/profile/R8 verification (`verify_apk.py`), versioned/rolling GitHub Release publishing (`publish.py`), and old-release pruning (`cleanup.py`).
   - `infra/runners/` — Python `unittest` (`unittest_runner.py`), Rust `cargo test` (`cargo_runner.py`), Rust libFuzzer/ASan (`rust_fuzz.py`), CI Docker E2E VM lifecycle (`docker_vm.py`), native & Android isolated-retry runners (`native_retries.py`, `android_retries.py`), Android emulator E2E & Release APK E2E runners (`android_e2e.py`, `android_release_e2e.py`), Jetpack Micro/Macrobenchmark runners (`android_microbenchmark.py`, `android_macrobenchmark.py`, `android_benchmark_outputs.py`, `baseline_profile.py`), Android Perfetto recording (`android_perfetto.py`), and emulator failure diagnostics (`emulator_diagnostics.py`).
   - `infra/reporting/` — Allure 3 JSON result model (`allure_model.py`), JUnit XML + Roborazzi golden diff converter (`junit_converter.py`), shard merger + retry folding (`merger.py`), Markdown step summaries (`markdown.py`), suite/retry metrics & SVG badges (`metrics.py`, `badges.py`), trend history & flakiness HTML (`history.py`, `flakiness.py`), compact run outcomes & Test ROI ledger/dashboard (`outcomes.py`, `test_roi.py`, `sync_test_roi.py`, `test_roi_page.py`), benchmark processing & HTML dashboard (`benchmarks.py`, `benchmarks_page.py`), Perfetto trace staging (`daemon_traces.py`), GitHub Pages bundle staging (`pages_site.py`), Allure 3 CLI report builder (`allure_cli.py`, `allure-cli/`, `ci_report.py`), CI workflow Gantt timing analysis (`ci_timing.py`), and rolling 5-run CI runtime badge & dashboard (`ci_runtime.py`).
   - `infra/tests/` — Unit tests for `infra`, executed in CI via `python-tooling-tests` and required by `ci-gate`.
3. **`scripts/` — Local developer scripts, git hooks, and cross-language standalone tools:**
   - `scripts/static-checks.sh` — Runs `ruff`, `ty`, `vulture`, `ktfmt`, `detekt`, `rustfmt`, `clippy`, `shellcheck`, and `actionlint` using pinned cached binaries, plus the repository's own checks (dependency rules, file sizes, doc links).
   - `scripts/run-tla-checks.sh` — Downloads/verifies pinned `tla2tools.jar` and runs exhaustive TLC checks against `specs/tla/`.
   - `scripts/check_commit_attribution.py` — Enforces commit/PR attribution policy in git hooks and CI.
   - `scripts/daemon_build_hash.py` — Computes the 40-character `AGENTSTERM_BUILD_HASH` matching `daemon/build.rs` (shared by Gradle, Kotlin/Rust tests, and `infra`).
   - `scripts/release_signing.py` — Stdlib + `openssl` Ed25519 keygen, signing, and verification for daemon release checksums (shared by local dev, installer tests, Docker E2E, and `infra/release`).
   - `scripts/ensure-debug-keystore.sh`, `scripts/install-android-sdk.sh`, `scripts/build-libghostty-vt.sh` — Local & CI Android build helpers.
   - `scripts/install-git-hooks.sh` & `scripts/git-hooks/` — Shared `pre-commit`, `commit-msg`, and `pre-push` git hooks.
   - `scripts/tests/` — Unit tests for the local scripts, git hooks, standalone tools, and CI supply-chain invariants (`test_supply_chain_invariants.py`).

For CI job topology, change-aware skipping, the docs-only fast path, isolated retry policy, Allure 3 test reporting, and local verification commands, see [Testing Guide](testing.md#ci-pipeline-gating-retries--reporting).

---

## Related Docs

- [Testing Guide](testing.md) — testing philosophy, full test landscape (PBT, TLA+, fuzzing, crash-consistency, soak, E2E, benchmarks), Allure 3 reporting, and CI gating
- [Virtual Desktop](virtual-desktop.md) — daemon-managed display and browser that the app shows live
- [Interactive PTY Architecture](pty-architecture.md) — opt-in PTY daemon subsystem, WebSocket replay protocol, `libghostty-vt` JNI bridge, and mobile terminal UI
- [Daemon API Contract](daemon-api.md) — HTTP and WebSocket endpoints served by `agentsterm-daemon`
- [Notes & Reminders](reminders.md) — persistent notes, multi-rule schedule schema, strict tab locking, and `agentsterm-daemon reminder` CLI
- [VM Daemon Setup & Operations](vm-daemon.md) — installation, service lifecycle, and CLI commands
- [Development & Releases](development.md) — local build toolchains, emulator setup, live tracing, APK builds, and verified releases
