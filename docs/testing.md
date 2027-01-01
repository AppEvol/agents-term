# Testing Guide

Comprehensive reference for the AgentsTerm testing philosophy, test layers (Android app, Rust VM daemon, formal verification, fuzzing, crash-consistency, soak, E2E, and performance benchmarks), local commands, and CI merge gates.

## Testing Philosophy

Our testing strategy is built around three core principles:

1. **Prefer tests that catch real bugs.** Focus test effort on real invariants, state transitions, failure/crash boundaries, untrusted inputs, wire contracts, resource leaks, and end-to-end flows — the classes of bugs that lose user data, corrupt state, desynchronize tabs, or crash the app or daemon in production.
2. **Avoid change-detector ("guard-changing") tests.** Do not write brittle tests that merely mirror current implementation details, private helper call sequences, or incidental layout/text specifics where correctness is not at stake. A test that breaks on a valid refactor without catching a real defect slows down development and adds noise rather than safety. Assert observable contracts, invariants, and user-visible outcomes instead.
3. **Every test must earn its keep in CI.** Every test in this repository must run in GitHub Actions (`.github/workflows/batch_submit_queue.yml` and `.github/workflows/main_release.yml`) and hard-block pull request merges into `main` through the `ci-gate` (`All Required CI Checks`) job. If a test is not valuable or reliable enough to gate merges, do not add or keep it.

## Testing Landscape at a Glance

| Layer | Scope & Primary Location | Local Command | CI Job |
| --- | --- | --- | --- |
| Static checks & Android Lint | Formatting, lint, types, dead code across Python, Kotlin, Rust, shell, workflows | `scripts/static-checks.sh` & `gradle lintAllDebug` | `static-checks`, `android-lint`, `android-dependency-health` |
| Android unit & Compose UI tests | ViewModels, state reducers, Robolectric Compose UI, host `libghostty-vt` JNI across `:app`, `:core-*`, `:ui-markdown`, `:feature-*` | `gradle testDebugUnitTest` | `android-build-and-unit` |
| Compose accessibility semantics audit | TalkBack accessible-label, `touchBoundsInRoot >= 48dp`, and icon-control size checks across app chrome, sheets, composer, settings, desktop, and PTY (`AccessibilityAuditTest`) | `gradle :app:testDebugUnitTest --tests '*AccessibilityAuditTest*'` | `android-build-and-unit` |
| Android process death & state restoration | Compose `StateRestorationTester` and `Parcel`-round-tripped `Bundle` process-death restoration across tabs, drafts, scroll, edit overlay, PTY, routes, and Notes (`ComposeStateRestorationTest`, `ProcessDeathRestorationTest`, `NoteStateRestorationTest`) | `gradle :app:testDebugUnitTest --tests '*StateRestorationTest*' --tests '*ProcessDeathRestorationTest*'` & `:feature-reminders:testDebugUnitTest` | `android-build-and-unit` |
| Wire contract tests | Generated Kotlin wire models (`WireModels.kt`) and shared REST/WS JSON fixtures (`contracts/wire-v1/`, `WireContractTest.kt`, daemon tests) | `gradle :app:testDebugUnitTest --tests '*WireContractTest*'` & `cargo test --manifest-path daemon/Cargo.toml protocol::` | `android-build-and-unit`, `rust-daemon-build-and-test` |
| Markdown visual goldens | Pixel-diff Roborazzi snapshots across widths, themes, font scales (`MarkdownGoldenTest`, `VirtualizedMarkdownGoldenTest` in `:ui-markdown`) | `gradle :ui-markdown:testDebugUnitTest --tests '*MarkdownGoldenTest*'` | `android-build-and-unit` |
| Chrome visual goldens | Pixel-diff Roborazzi snapshots of the theme-dependent app chrome in every theme (`ChromeGoldenTest`) | `gradle :app:testDebugUnitTest --tests '*ChromeGoldenTest*'` | `android-build-and-unit` |
| Stateful property-based tests (PBT) | Seeded shrinking tests for sync/pagination, streaming Markdown, metamorphic cache/virtualization oracles, daemon store & turn queues (`android/app/src/test/.../pbt/`, `android/ui/markdown/src/test/`, `daemon/src/**/*pbt_tests.rs`) | `gradle :app:testDebugUnitTest --tests '*.pbt.*'` & `:ui-markdown:testDebugUnitTest --tests '*MarkdownCacheMetamorphicPbtTest*'` & `cargo test --manifest-path daemon/Cargo.toml pbt_tests` | `android-build-and-unit`, `rust-daemon-build-and-test` |
| TLA+ formal verification & trace validation | Exhaustive TLC model checking (`TabHistorySync.tla`, `OptimisticSendQueue.tla`) + real Kotlin execution trace validation (`TabHistorySyncVerificationTest`, `OptimisticSendVerificationTest` in `:core-sync`) | `scripts/run-tla-checks.sh` & `gradle :core-sync:testDebugUnitTest --tests '*VerificationTest*'` | `tla-verification`, `android-build-and-unit` |
| Rust mutation testing (`daemon`, scheduled/manual) | Targeted `cargo-mutants` profiles (`security`, `parsers`, `queue-sync`, `all`) over high-risk daemon modules (`daemon/.config/mutants.toml`, `scripts/run-mutation-tests.sh`) | `scripts/run-mutation-tests.sh --profile security` | `rust-mutants.yml` (weekly + manual) |
| Anneal formal verification (`daemon`) | Lean 4 proofs over Rust MIR (`specs/anneal/`) for `pty/ring_math.rs`, `store/page_plan.rs`, `sys/security_checks.rs` under `-Coverflow-checks=yes` | `scripts/run-anneal-checks.sh` | `rust-daemon-anneal` |
| Coverage-guided fuzzing (`daemon`) | 9 `cargo-fuzz`/libFuzzer + ASan targets (`daemon/fuzz/`) + stable corpus replay (`daemon/tests/fuzz_corpus_replay.rs`) | `cargo test --manifest-path daemon/Cargo.toml --features fuzzing --test fuzz_corpus_replay` (stable) / `python3 -m infra rust-fuzz` (nightly) | `rust-daemon-fuzz`, `rust-daemon-build-and-test` |
| Crash-consistency & fault injection (`daemon`) | `#[cfg(test)]` path-scoped failpoints (`daemon/src/sys/failpoint.rs`) for persistence (`store/crash_tests.rs`) & self-update (`update/crash_tests.rs`, `tests/self_update.rs`) | `cargo test --manifest-path daemon/Cargo.toml crash_tests` & `cargo test --manifest-path daemon/Cargo.toml --test self_update` | `rust-daemon-build-and-test` |
| Resource-leak soak tests | Long-cycle FD, child/zombie PID, RSS, and repository/cache/PTY retention checks (`daemon/tests/resource_leak_soak.rs`, `ResourceLeakSoakTest.kt`) | `cargo test --manifest-path daemon/Cargo.toml --test resource_leak_soak` & `gradle :app:testDebugUnitTest --tests '*ResourceLeakSoakTest*'` | `rust-daemon-build-and-test`, `android-build-and-unit` |
| Network chaos proxy integration tests | In-process TCP/WS fault proxies (`daemon/tests/network_chaos.rs`, `android/app/src/test/.../chaos/`) injecting blackholes, 2 KB/s throttling, RSTs, and jitter | `cargo test --manifest-path daemon/Cargo.toml --test network_chaos` & `gradle :app:testDebugUnitTest --tests 'com.appevol.agentsterm.chaos.*'` | `rust-daemon-build-and-test`, `android-build-and-unit` |
| Rust daemon & POSIX installer tests | Daemon unit/integration/CLI suites (`daemon/src/`, `daemon/tests/`), static musl binaries, and POSIX `install.sh` tests (`daemon/installer/test_install.py`) | `cargo test --manifest-path daemon/Cargo.toml` & `python3 -m unittest discover -s daemon/installer` | `rust-daemon-build-and-test`, `rust-daemon-musl-build`, `installer-tests` |
| Multi-distro Docker VM E2E | Headless daemon install/runtime matrix across 7 Linux distros packed into 3 runner buckets, including the [virtual desktop](virtual-desktop.md#testing) against each distro's real `Xvnc` (`e2e/docker-vm/`) | `python3 -W error::ResourceWarning -m unittest discover -s e2e/docker-vm -v` | `linux-vm-e2e` (3 buckets) |
| Android Emulator instrumented E2E | Prebuilt `x86_64` debug APKs running Compose UI + mock daemon (`android-e2e`) and real Docker VM SSH bootstrap/PTY flows (`android-e2e-real-vm`) (`android/app/src/androidTest/`) | Rely on CI; target single tests locally only when debugging | `android-e2e-build`, `android-e2e`, `android-e2e-real-vm` |
| Release APK E2E (R8-minified, non-debuggable) | Prebuilt `:app:releaseE2e` + R8 mapping verification feeding host-driven Python + UiAutomator + real Docker VM & `agents_term_app_cli` (`e2e/release-apk/`, `android/release-e2e/`) | Rely on CI (emulator + Docker VM job) | `release-apk-e2e-build`, `release-apk-e2e` |
| Jetpack Microbenchmarks & Macrobenchmarks | `core-markdown`/`core-data`/`core-terminal`/UI-tree latency & allocations (`android/benchmarks/micro/src/androidTest/`), cold startup/scrolling/PTY/Baseline Profile (`android/benchmarks/macro/src/main/`) | Rely on CI (emulator/device benchmark jobs) | `baseline-profile-build` + `baseline-profile-generate` (3 shards) + `baseline-profile-merge`; PR/`merge_group` smoke mode (`android-microbenchmark-smoke` 1 shard, `android-macrobenchmark-smoke` 4 shards); `main_benchmarks.yml` / fallback `main_release.yml` full mode (`android-microbenchmark` 4 shards, `android-macrobenchmark` 4 shards) |
| CI, infra & viewer Python tests | Unit tests for `scripts/`, `infra/`, and `artifact-viewer/` | `python3 -W error::ResourceWarning -m unittest discover -s scripts/tests -v` (and `infra/tests`, `artifact-viewer/tests`) | `python-tooling-tests` |

---

## Static Checks & Android Lint

All non-Android static checks run through a single entry point that CI also invokes:

```bash
scripts/static-checks.sh          # check only
scripts/static-checks.sh --fix    # apply safe automatic fixes, then check
gradle lintAllDebug buildHealth   # Android Lint + Gradle dependency hygiene (requires ANDROID_HOME)
python3 scripts/check_compose_stability.py  # after `gradle :app:compileDebugKotlin -Pagentsterm.composeCompilerReports=true`
```

`scripts/static-checks.sh` requires a JDK on `PATH` plus `uv` or `python3 -m venv`, and caches its pinned tools under `~/.cache/agentsterm-static-checks` on first use.

Tools enforced:
- **Python:** `ruff` (lint, import order, formatting), `ty` (type checking), `vulture` (dead code), configured in `pyproject.toml`.
- **Kotlin & Android:** `ktfmt` (`--kotlinlang-style`, AOSP 100-char formatting and import order) and `detekt` (`config/detekt/detekt.yml`). In parallel jobs, `android-lint` enforces Android Lint (`gradle lintAllDebug`, shared rules in `android/build-logic/`) and `android-dependency-health` enforces Gradle dependency hygiene (`gradle buildHealthDebug` with release/benchmark variants ignored, plus `:microbenchmark:projectHealth`, via `com.autonomousapps.dependency-analysis`). In `android-build-and-unit` (`python3 -m infra build-android-unit --skip-lint`), Gradle enforces Compose Compiler stability/skippability for hot chat, markdown, and terminal composables (`scripts/check_compose_stability.py` against `config/compose-stability-guard.json` and `config/compose-stability.conf`).
- **Rust:** `rustfmt` (both `daemon/` and `daemon/fuzz/`), `clippy` (`--all-targets -- -D warnings`, pinned in `rust-toolchain.toml`, with `[lints.clippy]` in `daemon/Cargo.toml` and `daemon/clippy.toml` enforcing `unwrap_used`, `expect_used`, `panic`, `large_futures`, and `too_many_lines` on production code), and offline `cargo-deny` (`licenses bans sources` against `daemon/deny.toml`; RustSec `advisories` run daily in `.github/workflows/rust-advisories.yml`).
- **Architecture & Size Ratchets:** `scripts/check_dependencies.py` enforces declarative internal layering DAGs and per-file ratchets in `config/dependency-rules.json` across `daemon/src/`, `android/core/*` Gradle modules, `android/app/` packages, and `infra/`. `scripts/check_file_sizes.py` enforces the 2,000-LOC production file cap and per-file ratchets in `config/file-size-ratchets.json` across Kotlin (`android/**/src/main/`) and Rust (`daemon/src/`).
- **Doc links:** `scripts/check_doc_links.py` fails when a tracked `.md` file (except `docs/features_logs/`) links to a missing file, or names a missing repository path in backticks (`daemon/src/...`). Globs, `<placeholders>`, `...` and ignored build outputs are skipped. Update the docs in the same change that moves a file; stage new files with `git add` first, because only tracked files count. It runs in `static-checks`, so documentation-only pull requests run it too.
- **Dependency Updates:** `.github/dependabot.yml` runs weekly grouped, 7-day cooled-down dependency update monitoring across Gradle, Cargo (`daemon` and `daemon/fuzz`), GitHub Actions, and npm (`infra/reporting/allure-cli`).
- **Shell & Workflows:** `shellcheck` over `git ls-files '*.sh'` (stage new shell scripts with `git add` before running) and `actionlint` over `.github/workflows/*.yml`.

**Rules:**
- Fix findings instead of silencing them.
- Both detekt and Android Lint baselines have been burned down to zero and deleted — never reintroduce `baseline.xml` or `lint-baseline.xml`.
- Suppress an individual finding inline (`# noqa: RULE`, `@Suppress("Rule")`, `# shellcheck disable=SCxxxx`, `tools:ignore="..."`) only with a brief reason in a comment.

---

## Wire Contract

The Rust types in `daemon/src/protocol/` are the single definition of the JSON the app and the daemon exchange (REST bodies, WebSocket events, PTY control messages). Two sets of files are generated from them and checked in:

| Generated file | What it is | Read by |
| --- | --- | --- |
| `android/core/data/src/main/java/com/appevol/agentsterm/data/WireModels.kt` | The app's Moshi data classes, one per Rust wire type | The Android app |
| `contracts/wire-v1/*.json` (except `client_requests.json`) | One sample of each message as the daemon serializes it | `WireContractTest.kt`, which checks that the app decodes them |

**Changing a wire type.** Edit the Rust struct or enum, then regenerate both sets of files with one command from the repository root and commit the result:

```bash
UPDATE_CONTRACT_FIXTURES=1 cargo test --manifest-path daemon/Cargo.toml protocol::
```

Never edit `WireModels.kt` by hand. If a new type is not picked up, add it to `register_app_wire_types` in `daemon/src/protocol/kotlin_codegen.rs`, which lists the types the app uses. `contracts/wire-v1/client_requests.json` holds the requests the app sends and is written by hand: `WireContractTest.kt` checks that the app encodes exactly those, and the daemon's tests check that it accepts them.

**How a Rust field becomes a Kotlin property.**

| Rust | Kotlin |
| --- | --- |
| A field serde requires | A property with no default, so the caller must pass it |
| `#[serde(default)]` on a field | The same default value |
| `#[serde(default)]` on a struct | Every property gets its `Default` value |
| `Option<T>` | `T?`, default `null` |
| `i64`, `u64` | `Long` |
| `i32`, `u32`, `u16`, `usize` | `Int` |
| `serde_json::Value` | `Any?` |
| Closed string enum (`TabStatus`, `MessageStatus`, `ToolCallStatus`, `PermissionMode`, `MessageRole`, `MessageSegmentType`, `TabSyncMode`, `WhenBusy`) | Kotlin `enum class` with `@Json(name = ...)` and `wireValue` |
| Open string enum (`AgentKind`, `DaemonUpdatePhase`) | Kotlin `sealed interface` with known singletons, fallback subtype (`Other` / `Unknown`), and custom Moshi `JsonAdapter` |
| Internally-tagged enum (`#[serde(tag = "type")]`: `WsServerEvent`, `WsClientMessage`, `PtyServerControl`, `PtyClientCommand`) | Kotlin `sealed interface` with per-variant `@JsonClass(generateAdapter = true)` subtypes, `PolymorphicJsonAdapterFactory` registration in `addWireModelAdapters()`, and an `Unknown(type: String)` fallback on server envelopes |
| Untagged object enum (`SendMessageResponse`) | One flat class with every variant's fields |
| `#[cfg_attr(test, schemars(skip))]` on a field | Left out (for fields the app does not use) |

Doc comments on Rust types and fields are copied to the Kotlin classes. What the app computes from a wire model (for example `TabRecord.agentLabel`) is an extension in `WireModelExtensions.kt`, because the generated classes hold only the fields.

**What keeps the files in sync in CI.**

- The daemon test `protocol::kotlin_codegen::kotlin_wire_models_match_the_rust_wire_types` regenerates `WireModels.kt` in memory and fails when the checked-in file differs. The fixture tests in `daemon/src/protocol/contract_tests.rs` do the same for the JSON fixtures. Both run in the `rust-daemon-build-and-test` job.
- That job runs whenever the daemon's sources change, and also whenever `WireModels.kt` or anything under `contracts/` changes (`infra/policy/change_check.py`), so a hand edit of a generated file fails CI even in a pull request that touches nothing else.
- `scripts/static-checks.sh` runs ktfmt over `WireModels.kt` like any other Kotlin file. The generator writes ktfmt's format, so the file must not be reformatted by hand.

**The one compatibility rule.** The app and the daemon run matching versions, with one exception: right after an app update, the app talks to the previous daemon just long enough to update it. For that it reads the older daemon's `ServerInfo` and `DaemonUpdateStatus`, so both structs (and the capability structs inside `ServerInfo`) carry `#[serde(default)]` on the struct, which makes every generated Kotlin property optional. Keep it that way when adding fields to them. A field added to any other type the WebSocket `snapshot` carries (`TabRecord`, `ClosedTabSummary`, `ModelThroughput`) should also get `#[serde(default)]`, or the app cannot read an older daemon's snapshot and cannot offer the update.

---

## Android Unit, Compose UI, & Wire Contract Tests

```bash
export ANDROID_HOME="$HOME/Android/Sdk"  # or /opt/android-sdk if installed there
gradle testDebugUnitTest                 # runs :app and all :core-* unit test suites
```

- **Java 21 requirement:** Robolectric requires JDK 21 for its Android SDK 36 sandbox. `android/app/build.gradle.kts` requests a Java 21 toolchain automatically for test tasks even when the default JDK is older — do not switch `JAVA_HOME` to work around a test failure.
- **Native `libghostty-vt` JNI unit tests:** `buildGhosttyVtHostNative` compiles a host Linux shared library (`android/feature/terminal/build/ghostty-vt/host/libghostty_vt_jni.so`) wired into JVM test tasks so `GhosttyVtEngineTest` exercises the real terminal engine without an emulator (see [Interactive PTY Architecture](pty-architecture.md#testing--ci-coverage)).
- **Shared wire contracts:** the app's Kotlin wire models are generated from the daemon's Rust types, and both sides validate against shared JSON fixtures. See [Wire Contract](#wire-contract) below.
- **Compose accessibility semantics audit:** `AccessibilityAuditTest` (`android/app/src/test/java/com/appevol/agentsterm/ui/AccessibilityAuditTest.kt`) walks the merged Compose semantics tree across chrome scenes, dialogs, menus, composer states, settings, new-tab sheet, desktop views, and PTY bars, asserting accessible labels (`Text` / `EditableText` / `ContentDescription` / `StateDescription`), `touchBoundsInRoot >= 48dp`, and non-cramped icon-only control sizes (`>= 32dp`) with stale-exemption ratcheting.
- **CI note:** CI executes Android unit tests across `:app` and all unit-testable `:core-*`, `:ui-*`, and `:feature-*` modules via `python3 -m infra android-retries android-unit`.

### Android Process Death & State Restoration

Process-death and Compose state restoration are verified at both the composable and `Activity`/`ViewModel` boundaries without requiring an emulator:

- **`ComposeStateRestorationTest.kt` (`:app`):** Uses Compose `StateRestorationTester` to verify per-tab composer drafts across post-restore empty frames and tab reordering, `EditMessageOverlayContent` unsaved edits and cleared reply strips, `PtyTerminalWorkspace` font-size preservation and fresh session reattachment, and tab-scoped `ChatWorkspace` scroll / `autoScrollPinned` isolation.
- **`ProcessDeathRestorationTest.kt` (`:app`):** Marshals saved `Bundle` instances through an Android `Parcel` before destroying and recreating `MainActivity` and `MainViewModel` (`SavedStateHandle`), covering active streaming/queued tabs via `MockWebServer`, `AppRoute` settings/connect history, offline Notes mirror fallback, and one-shot consumption of deep links and `EXTRA_OPEN_NOTE_ID` intents.
- **`NoteStateRestorationTest.kt` (`:feature-reminders`):** Verifies `NoteFullModeScreen` restores unsaved title, body, Markdown preview toggle, complex-schedule flag, and simple schedule fields across `StateRestorationTester` recreation.

```bash
gradle :app:testDebugUnitTest --tests '*ComposeStateRestorationTest*' --tests '*ProcessDeathRestorationTest*'
gradle :feature-reminders:testDebugUnitTest --tests '*NoteStateRestorationTest*'
```

---

## Markdown Visual Golden Tests (Roborazzi)

Chat Markdown is parsed by commonmark-java (`MarkdownParser`) into an immutable block tree, then rendered by composables in `:ui-markdown` (`android/ui/markdown/src/main/java/com/appevol/agentsterm/ui/markdown/`). Always fix syntax handling in the parser rather than via string matching in the UI.

- `MarkdownGoldenTest` and `VirtualizedMarkdownGoldenTest` render documents in `android/ui/markdown/src/test/resources/markdown-samples/` with `MarkdownText` across phone widths, densities, font scales, and themes, comparing pixels against snapshots in `android/ui/markdown/src/test/snapshots/markdown/` under Robolectric (no emulator needed).
- When a rendering change is intentional, record updated goldens **on Linux** (text rendering differs across OSes), inspect every changed PNG, and commit them with the change:

  ```bash
  gradle :ui-markdown:testDebugUnitTest --tests '*MarkdownGoldenTest*' -Pgoldens=record
  ```

- On failure, inspect `*_compare.png` under `android/ui/markdown/build/outputs/roborazzi/` (or the `golden-image-differences` CI artifact), which shows the golden, actual rendering, and pixel diff side by side.
- To cover a new Markdown feature, add it to an existing sample document or add a new sample to `MarkdownGoldenTest`.

### Chrome Visual Golden Tests

`ChromeGoldenTest` (`android/app/src/test/java/com/appevol/agentsterm/ui/theme/`) is the same kind of test for the app chrome, the surfaces that each theme draws its own way. It guards changes to how themes are built (`ui/theme/`) that are meant to leave the app looking the same.

- It draws each surface in every theme except System (which is Daylight or Midnight), at one phone width (412dp) and the default font size, and compares the pixels with `android/app/src/test/snapshots/chrome/<surface>__<theme>.png`.
- The surfaces are the tab drawer, the workspace bars (top bar, quick tab strip and task summary banner), the chat composer (idle with a draft, working with a queued message, and with slash skill suggestions), the connect screen, a sheet of the themed controls (`Controls.kt`), `ThemedAlertDialog`, the top bar's overflow menu, and the long-press message overlay (for an assistant message and for one of the user's). Their fixed app states are in `ChromeGoldenScenes.kt`.
- The compose test clock holds animations that never end (working dots, the falling code of the 90s Hacking hero) on their first frame, and the scenes read no clock, network or build version, so reruns produce the same bytes. Keep it that way when adding a scene: a golden that changes between runs is worse than none.
- Record, inspect and commit the images the same way as the Markdown goldens, and read failures from the same `*_compare.png` files and `golden-image-differences` CI artifact:

  ```bash
  gradle :app:testDebugUnitTest --tests '*ChromeGoldenTest*' -Pgoldens=record
  ```

- To cover another surface, add a scene to `ChromeGoldenScenes.kt` and an entry to `ChromeGoldenTest.Surface`. A dialog or a menu opens in a window of its own, so mark its entry `floating` to capture the whole screen.

---

## Stateful Property-Based Testing (PBT)

Stateful property-based tests generate randomized action sequences and inputs against small reference models, then shrink any failing sequence to a minimal reproducible counterexample.

### Kotlin PBT (`android/app/src/test/java/com/appevol/agentsterm/pbt/`)

Built on a zero-dependency deterministic PRNG and ddmin sequence/chunk shrinker (`PropertyTestHarness.kt`) so it runs natively inside JUnit 4 + `runTest`/`StandardTestDispatcher` with fixed CI seeds (zero flakiness):

- **`TabHistorySyncPbtTest.kt`:** Drives `AgentsTermRepository`, `TabMessageSyncTracker`, `PendingDeltaBuffer`, and `WorkspaceState` against a canonical in-memory server oracle across arbitrary interleavings of tab creation/deletion/revival, streaming deltas, tool-call updates, out-of-order HTTP responses, backward pagination, reconnects, and failures. Asserts no lost/duplicated messages, server order preservation, convergence after quiescence, no deleted-tab resurrection, and immutable prefix preservation.
- **`StreamingMarkdownPbtTest.kt`:** Splits generated Markdown documents (headings, nested/task/`• ` lists, fences, tables, quotes, inline styles, CRLF) at random chunk boundaries and asserts `StreamingMarkdownState.update(...) == MarkdownParser.parse(...)` at every step, frozen-prefix reference identity, and `AsyncMarkdownSession` coalescing invariants.
- **`ChatFeedMetamorphicPbtTest.kt`:** Drives `ChatTabFeedPipeline` and `ChatFeedStore` through seeded sequences of streaming deltas, segment slot swaps/shrinks, message edits with tail truncation, `PendingOutgoingMessage` reconciliations, LRU tab evictions, and throughput expiry, asserting exact structural equality against fresh cold rebuilds with caches bypassed.
- **`MarkdownCacheMetamorphicPbtTest.kt` (`:ui-markdown`):** Drives `InlineTextCache`, `CodeChip` render cache, `MarkdownTableColumnWidthCache`, `VirtualizedMarkdownTableRow` vs `MarkdownTable` width parity, `MathLayoutCache`, and chunked code-block splitting/horizontal scroll state under seeded mutations and theme/font/layout-direction switches, verifying exact parity against uncached cold builds.

Run locally (optionally overriding seed or iteration count for deeper local exploration):

```bash
gradle :app:testDebugUnitTest --tests 'com.appevol.agentsterm.pbt.*'
gradle :ui-markdown:testDebugUnitTest --tests '*MarkdownCacheMetamorphicPbtTest*'
gradle :app:testDebugUnitTest --tests 'com.appevol.agentsterm.pbt.*' -Dpbt.seed=12345 -Dpbt.iterations=500
```

### Rust PBT (`daemon/`)

Uses `proptest` under `[dev-dependencies]` (zero release binary overhead; `failure_persistence: None` so CI never mutates the working tree):

- **`daemon/src/store/pbt_tests.rs`:** `StateStore` CRUD, pagination (`before`/`after` cursors, `has_more`), message pinning (`set_message_pinned`, pin preservation across in-place `update_message` finalization, and `pinned_messages` pagination/reload invariants), queued skills cleanup, save+reload round-trips, and throughput metrics.
- **`daemon/src/runner/pbt_tests.rs`:** `AgentRunner` turn/queue state machine (enqueue, edit/remove, interrupt, `finalize_turn`, idle notifications, stale-turn isolation) plus stream filter/splitter chunk-equivalence (`BoundedLineSplitter`, `ShellOutputTracker`, `TaskSummaryStreamFilter`, `WorkDoneStreamFilter`).
- **`daemon/src/harnesses/turn_pbt_tests.rs`:** `union_interval_ms`, `cumulative_delta`, `truncate_chars`, `BlockBreaks`, and randomized JSONL turn streams into `ClaudeTurn`, `CodexTurn`, and `AgyTurn`.
- **`daemon/src/harnesses/security_pbt_tests.rs` & `daemon/src/security_pbt_tests.rs`:** Security invariants for harness CLI flag-injection & sandbox enforcement (`Claude`, `Codex`, `Agy`), model/session validators, TOML string escaping, host/username/tab-ID validation, systemd unit & crontab escaping, curl `-K` config escaping, `http_client` CRLF/NUL prevention, and `0700`/`0600` filesystem permission & symlink guards (paired with the exhaustive router-wide HTTP/WS sweep in `daemon/tests/security_invariants.rs`).

```bash
cargo test --manifest-path daemon/Cargo.toml pbt_tests
```

---

## TLA+ Formal Verification & Trace Validation

Formal TLA+ specifications live under `specs/tla/` (see [`specs/tla/README.md`](../specs/tla/README.md)) and verify protocol-level concurrency and state invariants across the Android sync and optimistic-send layers:

- **Exhaustive model checks (`specs/tla/TabHistorySync.tla`, `specs/tla/OptimisticSendQueue.tla`):** Checked in single-tab (`TabHistorySyncSingleTab.cfg`), multi-tab symmetry (`TabHistorySyncMultiTab.cfg`), and 3-mutation optimistic-send/queue symmetry (`OptimisticSendQueue.cfg`) configurations by TLC in the `tla-verification` CI job.
- **Implementation trace validation (`TabHistorySyncTrace.tla` + `TabHistorySyncVerificationTest.kt`, `OptimisticSendQueueTrace.tla` + `OptimisticSendVerificationTest.kt`):** Drive the real Kotlin `AgentsTermRepository`, `OutgoingPromptController`, `WorkspaceStore`, and `PendingOutgoingMessage` across adversarial and seeded randomized interleavings, record observed transitions into `TraceData.tla`, and invoke TLC during `:core-sync:testDebugUnitTest` to verify the real code satisfies the TLA+ invariants.

Run locally (`scripts/run-tla-checks.sh` downloads and SHA-256 verifies the pinned `tla2tools.jar` on first use):

```bash
scripts/run-tla-checks.sh
gradle :core-sync:testDebugUnitTest --tests '*TabHistorySyncVerificationTest*' --tests '*OptimisticSendVerificationTest*'
```

---

## Targeted Rust Mutation Testing (`cargo-mutants`)

Mutation testing audits whether unit tests actually fail when subtle logic bugs (inverted conditions, boundary changes, skipped guards) are injected into high-risk daemon modules:

- **Configuration & runner:** `daemon/.config/mutants.toml` runs fast `--lib` unit tests only (excluding logging/tracing/formatting noise) via `scripts/run-mutation-tests.sh` with curated profiles: `security` (`auth.rs`, `verify.rs`), `parsers` (`stream.rs`, `skills.rs`, `replies.rs`, `http.rs`), `queue-sync` (`queue.rs`, `tab_messages.rs`), and `all`.
- **Scheduled & manual CI:** `.github/workflows/rust-mutants.yml` runs weekly (and on `workflow_dispatch` with a selectable profile), uploads `daemon/mutants.out/` as an artifact, and posts caught/missed/timeout counts to `$GITHUB_STEP_SUMMARY` without slowing down PR merges.

```bash
scripts/run-mutation-tests.sh --profile security --list
scripts/run-mutation-tests.sh --profile security --jobs 4
```

---

## Anneal Formal Verification (`daemon`)

Formal MIR-level Lean 4 proofs for safety- and security-critical pure logic in the Rust VM daemon live under `specs/anneal/` (see [`specs/anneal/README.md`](../specs/anneal/README.md)) and verify the exact production `.rs` modules directly with `cargo-anneal` (`0.2.0-alpha.16`) under `-Coverflow-checks=yes`:

- **`specs/anneal/pty_ring_math/` → `daemon/src/pty/ring_math.rs`:** Proves overflow-free clamping (`clamp_cols`, `clamp_rows`), ring-buffer append window preservation (`plan_append`), replay slice bounds (`plan_replay_tail`), and monotonic saturating cursor advance (`advance_cursor`).
- **`specs/anneal/store_page_plan/` → `daemon/src/store/page_plan.rs`:** Proves overflow-free page-size clamping (`clamp_page_limit`), guarded `afterSeq` / `before` / latest pagination slice bounds (`plan_after_seq_page`, `plan_before_page`, `plan_latest_page`), and saturating compaction thresholds (`should_compact_log`).
- **`specs/anneal/security_checks/` → `daemon/src/sys/security_checks.rs`:** Proves panic-free execution and exact functional contracts for 32-byte constant-time bearer-token diffing (`ct_diff_32`), path-traversal-safe tab ID validation (`is_safe_tab_id_bytes`), and PNG/JPEG/GIF/WebP attachment magic-byte sniffing (`sniff_image_kind`).

Run locally (`scripts/run-anneal-checks.sh` verifies all units in batch mode and audits every Receipt Schema v3 output with `--require-untainted --require-containment --allow-anneal-unstable=mir_ast,mir_semantics`):

```bash
scripts/run-anneal-checks.sh --ensure-tools   # first run: install pinned cargo-anneal + toolchain
scripts/run-anneal-checks.sh                  # verify all 3 units untainted + inspect receipts
scripts/run-anneal-checks.sh --unit pty_ring_math
```

**Scope caveats:** Proofs run under Anneal Stage-0 Alpha experimental MIR Profile v2 (`mir_ast`, `mir_semantics`) for `x86_64-unknown-linux-gnu` (`selected_unit` scope, 0 `sorry`, multi-kernel replay, sandboxed elaboration). Profile v2 does not model Stacked/Tree Borrows aliasing and leaves `correspondence` inapplicable; I/O, locking, filesystem syscalls, and networking remain covered by Rust unit/PBT/crash/soak tests, libFuzzer + ASan, and multi-distro Docker VM E2E suites.

---

## Coverage-Guided Fuzzing (`daemon`)

Because a panic in `agentsterm-daemon` terminates every active coding agent session on the VM, parser and untrusted-input boundaries in `daemon/` are protected by a hybrid fuzzing architecture:

- **Feature-gated library facade:** `daemon/src/lib.rs` gates `#[doc(hidden)] pub mod fuzz_targets` behind `#[cfg(any(test, feature = "fuzzing"))]` so production daemon builds never compile fuzz scaffolding, while `daemon/fuzz/` and `fuzz_corpus_replay` enable the `fuzzing` feature to exercise 9 pure, deterministic entrypoints:
  1. `harness_codex_turn` — Codex JSONL turns, sign-out detection, usage/RPC parsers
  2. `harness_agy_turn` — Antigravity JSONL turns, ANSI model list parser, usage parser
  3. `harness_claude_turn` — Claude JSONL turns, usage parser, interval union math
  4. `stream_filters` — Multi-chunk UTF-8 boundary slicing across `TaskSummaryStreamFilter`, `WorkDoneStreamFilter`, `BoundedLineSplitter`, `ShellOutputTracker`, prompt/command summarizers
  5. `update_verify_and_http` — Ed25519 key/signature verification, SHA-256 parsing, release URL/tag validation, HTTP chunked/Content-Length response parsing
  6. `protocol_wire` — Untrusted client/persisted JSON wire types and skill validation
  7. `pty_ring_and_proc` — `PtyStreamState` ring-buffer wraparound/replay, `/proc/<pid>/stat` parsing, incremental shell UTF-8 decoding
  8. `artifacts_and_attachments` — HTML title extraction, Gist URL parsing, image magic-byte sniffing, path-traversal guards
  9. `security_boundaries` — Harness `prepare_turn` flag-injection/sandbox invariants, model/session/host/username/tab-ID validators, HTTP Origin/Auth/Content-Type guards, systemd/crontab/curl `-K` escapers, and HTTP client CRLF/NUL prevention
- **Stable deterministic corpus replay (`daemon/tests/fuzz_corpus_replay.rs`):** Runs in CI under stable `cargo test --features fuzzing` in `<100ms`, replaying every seed and regression input committed under `daemon/fuzz/corpus/<target>/`.
- **Nightly libFuzzer + ASan CI job (`rust-daemon-fuzz`):** Runs in CI whenever daemon code, daemon tests, or `daemon/fuzz/` change (skipped on Android-only or docs-only PRs). Builds all 9 targets with pinned nightly Rust + `cargo-fuzz` (SanitizerCoverage + ASan + overflow checks), runs time-bounded fuzzing (`FUZZ_SECONDS_PER_TARGET`, default 15s/target), uploads crash artifacts under `daemon/fuzz/artifacts/` on failure, and hard-blocks PR merges via `ci-gate`.
- **Turning a crash into a permanent regression test:** Copy the minimized crash reproducer file from `daemon/fuzz/artifacts/<target>/` into `daemon/fuzz/corpus/<target>/` with a descriptive filename and commit it alongside the fix. Both `cargo test` and nightly `cargo-fuzz` will replay it forever.

```bash
# Fast deterministic corpus replay (stable Rust, no nightly needed)
cargo test --manifest-path daemon/Cargo.toml --features fuzzing --test fuzz_corpus_replay

# Full coverage-guided fuzzing locally (requires optional nightly + cargo-fuzz from install_deps.sh)
python3 -m infra rust-fuzz                          # all 9 targets
FUZZ_SECONDS_PER_TARGET=60 python3 -m infra rust-fuzz stream_filters
```

---

## Crash-Consistency & Fault-Injection Testing (`daemon`)

Per-tab state persistence (`daemon/src/store/persistence.rs`, `store/message_loader.rs`, `sys/config.rs`) and live self-updates (`daemon/src/update/`, `sys/install.rs`) are tested against mid-operation I/O failures, torn writes, and abrupt crashes:

- **Internal path-scoped failpoints (`daemon/src/sys/failpoint.rs`):** Compiled only under `#[cfg(test)]` (macro invocations compile to empty no-ops in release builds — zero binary overhead and zero extra dependencies). Failpoint rules are scoped by test root path prefix so tests run safely in parallel under standard `cargo test`. Supported faults include `ENOSPC`, `EIO`, `EACCES`, torn writes (`TornWrite`), and crash-without-cleanup (`CrashNoCleanup`).
- **Persistence crash suite (`daemon/src/store/crash_tests.rs`):** Injects faults at every write/append/sync/rename boundary for `workspace.json`, `tabs.jsonl`, `messages.jsonl` (including torn trailing append lines, ENOSPC mid-append rollbacks, mid-compaction crashes, and interrupted v1→v2 migrations), `model-throughput.json`, and `config.json`. Verifies atomic old-or-new state on reload, no silent deletion of tab directories when `tabs.jsonl` is corrupt or unreadable (corrupt files are quarantined), dirty-revision preservation for retries, streaming/working status recovery, and orphan `.tmp.*` sweeping.
- **Self-update & rollback crash suite (`daemon/src/update/crash_tests.rs` & `daemon/tests/self_update.rs`):** Verifies that `bin/agentsterm-daemon` is always an intact executable `v_old` or `v_new`, `update-pending.json` is persisted before swapping binaries and cleared only after `.prev` restore succeeds, `.prev` is never clobbered while an update is unconfirmed, and mid-stream download disconnects or interrupted rollbacks converge cleanly across real daemon restarts.

```bash
cargo test --manifest-path daemon/Cargo.toml crash_tests
cargo test --manifest-path daemon/Cargo.toml --test self_update
```

---

## Resource-Leak Soak Tests

Long-lived daemons and mobile sessions must not leak file descriptors, child/zombie processes, memory, or in-memory caches over repeated tab lifecycles:

- **Daemon soak (`daemon/tests/resource_leak_soak.rs`, Linux):** Runs 14 warmup batches plus 30 soak batches (120+ tab/PTY create-stream-close cycles) against a real `agentsterm-daemon` process and asserts bounded `/proc/<pid>/fd` drift (`<= 2` FDs), zero leaked child/zombie PIDs, and bounded `VmRSS` growth (`<= 16 MiB` over steady-state baseline).
- **Android soak (`android/app/src/test/java/com/appevol/agentsterm/sync/ResourceLeakSoakTest.kt`):** Exercises repeated tab/message/PTY/WebSocket lifecycles and cache churn, asserting bounded repository state, cache sizes, and clean resource disposal.

```bash
cargo test --manifest-path daemon/Cargo.toml --test resource_leak_soak
gradle :app:testDebugUnitTest --tests '*ResourceLeakSoakTest*'
```

---

## Network Chaos Proxy Tests

Real mobile failures occur across Wi-Fi ↔ 5G handoffs and degraded cellular links where loopback tests never see half-open sockets or mid-frame resets. Both sides include programmable in-process TCP fault proxies (`daemon/tests/common/chaos_proxy.rs` and `android/app/src/test/java/com/appevol/agentsterm/chaos/TcpChaosProxy.kt`) injecting silent blackholes (no FIN/RST), 2 KB/s upload throttling, mid-frame/mid-body/pre-response TCP RSTs (`SO_LINGER = 0`), small-chunk fragmentation, and seeded jitter:

- **Daemon chaos (`daemon/tests/network_chaos.rs`):** Exercises the real `agentsterm-daemon` binary on `/ws` (including `permessage-deflate`), `/api/tabs/:id/pty`, attachment uploads, and idempotent `clientMutationId` retries (`send`, `edit`, `interrupt`), verifying missed-Pong half-open client reaping, slow-reader eviction under broadcast bursts, orphan-free upload aborts, and `afterSeq` catch-up.
- **Android chaos (`android/app/src/test/java/com/appevol/agentsterm/chaos/`):** Exercises the real OkHttp TCP/WS stack across `AgentsTermRepository`, `AgentsTermApiClient`, `AttachmentController`, `PtyTabSession` (with `libghostty-vt` JNI), and `DesktopStreamSession`, verifying ping-timeout detection, exponential backoff, incremental WS catch-up, idempotent retries, download retries, throttled/aborted uploads, and desktop frame preservation.

```bash
cargo test --manifest-path daemon/Cargo.toml --test network_chaos
gradle :app:testDebugUnitTest --tests 'com.appevol.agentsterm.chaos.*'
```

---

## Rust Daemon Integration & POSIX Installer Tests

```bash
# All Rust unit, PBT, crash-consistency, fuzz corpus replay, soak, and integration tests
cargo test --manifest-path daemon/Cargo.toml

# POSIX installer (daemon/installer/install.sh) unit tests
python3 -m unittest discover -s daemon/installer
```

> **Safety rule for agents running inside AgentsTerm:** Agent sessions are child processes of the live `agentsterm-daemon`. Never restart `agentsterm-daemon` or `agentsterm-daemon.service`, never run `agentsterm-daemon install` or `daemon/installer/install.sh` against your real `$HOME`, and treat `$HOME/.agents-term/` as read-only. For manual daemon testing, always isolate with `AGENTSTERM_HOME=$(mktemp -d)` on a scratch port (e.g., `--port 7599`).

---

## End-to-End Suites (Docker VM & Android Emulator)

### Multi-Distro Linux Docker VM E2E (`e2e/docker-vm/`)

Tests the static musl Rust daemon binary, POSIX installer, service persistence, and runtime behavior across 7 realistic Linux distro containers (`ubuntu:24.04`, `ubuntu:22.04`, `debian:12-slim` wget-only, `almalinux:9`, `fedora:41` no-cron, `amazonlinux:2023` no-cron, and `alpine:3.21` musl/BusyBox/wget-only). In CI (`_daemon.yml`), the 7 targets are packed into 3 runner buckets (`ubuntu-lts`: Ubuntu 24.04 & 22.04; `debian-alpine`: Debian 12 & Alpine 3.21; `rpm-distros`: AlmaLinux 9, Fedora 41 & Amazon Linux 2023), running each target sequentially with `always() && !cancelled()` so every distro in a bucket reports its own Allure and daemon Perfetto trace artifacts even if an earlier target fails.

See [`e2e/docker-vm/README.md`](../e2e/docker-vm/README.md) for target details and local commands.

### Android Emulator Instrumented E2E (`android/app/src/androidTest/`)

The `androidTest` source set (`android/app/src/androidTest/`) runs full Compose UI + mock daemon (`ConnectAndBootstrapE2ETest`, `AgentChatAndTabsE2ETest`, `AppInspectionAndControlE2ETest`, `DaemonUpdateAndRollbackE2ETest`, `WorkspaceFeaturesE2ETest`, `FakeAgentsTermDaemonContractTest`, `HtmlArtifactViewerRenderingTest`, `ArtifactPreviewRendererTest`) and real Android Emulator ↔ Docker VM SSH bootstrap & PTY tests (`RealVmDockerE2ETest`), sharing harness infrastructure via `AgentsTermE2EHarness`.

In CI, a headless `android-e2e-build` job compiles `:app:assembleDebug` and `:app:assembleDebugAndroidTest` once (`-Pagentsterm.ghosttyVtAbis=x86_64`) and uploads `android-e2e-apks` (1-day retention). Two prebuilt-APK emulator jobs (`skip-android-setup: 'true'`, running via `adb install` + `adb shell am instrument`) execute in parallel:
- `android-e2e` runs the Compose & mock-daemon tests (`--not-class-filter com.appevol.agentsterm.RealVmDockerE2ETest`) without waiting on `daemon-binaries` or starting a Docker VM.
- `android-e2e-real-vm` runs `RealVmDockerE2ETest` (`--class-filter com.appevol.agentsterm.RealVmDockerE2ETest`) against the Docker VM once `daemon-binaries` is ready (from `change-check` or `rust-daemon-musl-build`).

### Release APK E2E — R8-Minified, Non-Debuggable (`e2e/release-apk/`, `android/release-e2e/`)

Because `:app:connectedDebugAndroidTest` exercises the unminified debug APK (`debuggable=true`), a dedicated `release-apk-e2e` CI pipeline tests the R8-minified, resource-shrunk, non-debuggable `:app:releaseE2e` variant (which inherits `release` with `OFFICIAL_RELEASE_BUILD=true` and signs with the debug keystore so PRs run without `RELEASE_KEYSTORE_BASE64`). A headless `release-apk-e2e-build` job runs `android-release-e2e --build-only` (building all 3 ABIs, verifying `mapping.txt` R8 invariants, and uploading `release-e2e-apks` with 1-day retention); once `daemon-binaries` is ready, `release-apk-e2e` downloads the prebuilt APKs and mapping file (`skip-android-setup: 'true'`) and runs `android-release-e2e --skip-build` against the Docker VM:

- **Packaging & R8 invariants:** Verifies `package=com.appevol.agentsterm`, `android:debuggable=false` (manifest + live `dumpsys package`), R8 obfuscation active alongside required Moshi / `GhosttyVtNative` / JSch keep rules in `mapping.txt`, and packaged `libghostty_vt_jni.so`.
- **Self-instrumenting UiAutomator helper (`android/release-e2e/`):** Performs OS-level interactions (`agentsterm://ssh?...` launch, real JSch SSH handshake + host-key confirm against Docker `sshd`, enabling Settings > Debug sharing + remote inspection/control, clipboard image paste via `FileProvider`, and dismissing the Android Share Sheet chooser).
- **Host-driven `agents_term_app_cli` & runtime matrix (`e2e/release-apk/test_release_apk_e2e.py`):** Runs the real static Rust `agentsterm-daemon app` CLI against the live minified APK across `status`, `ping`, `state`, `logs`, `logcat`, `crash`, `screenshot`, `ui`, `dump`, `record status`, `artifact-preview`, and UI control (`tap`/`type`/`scroll`/`key`), covering Moshi REST/WS streaming & tool calls, `libghostty-vt` JNI PTY output & resize, image attachment upload/download, HTML artifact WebView preview & `.html` share, Official channel `official-release-tag.txt` update check (against a local mock HTTP server), daemon update/rollback parsing, and clean crash-free logcat.

**Local guidance:** Avoid running the full Android instrumented E2E suites (`android-e2e`, `python3 -m infra android-e2e`, `python3 -m infra android-release-e2e`, or `:app:connectedDebugAndroidTest`) locally and rely on CI instead. Multiple agents often share one VM, ADB server, emulator, and forwarded ports (`2222`/`7591`), so `python3 -m infra android-retries android-e2e` and `python3 -m infra android-release-e2e` serialize runs VM-wide. Reserve local instrumented runs for narrowly targeted single-test debugging (see [Running the Emulator](development.md#running-the-emulator)).

---

## Performance Benchmarks, Baseline Profiles, & Perfetto Traces

### Jetpack Microbenchmarks & Macrobenchmarks

- **Microbenchmarks (`:microbenchmark`, sources in `android/benchmarks/micro/src/androidTest/`):** `StreamingStateMicrobenchmark`, `UiTreeMicrobenchmark`, `ThemeArtworkMicrobenchmark`, `PtyTerminalMicrobenchmark`, and `MarkdownMicrobenchmark` measure median/min/max latency and allocation counts for `:core-data`, UI-tree diff/pruning, `:core-ui` procedural mascots & theme scenes, `:core-terminal`, and `:core-markdown` hot paths. In `_android-benchmarks.yml`, a headless `microbenchmark-build` job compiles `:microbenchmark:assembleReleaseAndroidTest` once and uploads `microbenchmark-apks` (1-day retention). On PRs and `merge_group` (`batch_submit_queue.yml` passes `smoke_mode: true`), a single `android-microbenchmark-smoke` shard runs all 5 classes in Jetpack Benchmark `dryRunMode` (`--smoke`), publishing Allure JUnit results while skipping JSON/trace report uploads. On `main_benchmarks.yml` and full `main_release.yml` runs (`smoke_mode: false`), 4 parallel emulator shards (`streaming-state`, `ui-tree` + theme artwork, `pty-terminal`, `markdown`) run full measurements via `adb install` + `adb shell am instrument` (`skip-android-setup: 'true'`, no Gradle or JDK setup), and `microbenchmark-report` merges the `microbenchmark-raw-*` outputs. Trends from `main` are published at <https://appevol.github.io/agents-term/benchmarks.html>.
- **Macrobenchmarks (`:macrobenchmark`, sources in `android/benchmarks/macro/src/main/`):** Decoupled into two parallel pipelines in `_android-benchmarks.yml` (both compiling only the `x86_64` `libghostty-vt` ABI via `-Pagentsterm.ghosttyVtAbis=x86_64`). `baseline-profile-build` compiles `:app:assembleBenchmarkProfile` and `:macrobenchmark:assembleBenchmarkProfile` once, `baseline-profile-generate` fans out the 4 `BaselineProfileGenerator` `@Test` methods across 3 balanced prebuilt-APK emulator shards (`startup-and-new-tab`, `chat-and-tab-switch`, and `streaming-reply`, `--profile-gen-only --skip-profile-stage --class-filter ...`), and `baseline-profile-merge` merges/validates them into `android/app/build/generated/ci-baseline-profile/` (`--stage-profiles-from`), uploading the `baseline-profile` artifact (reused by `build-release-apk` on `main`) and caching it on `main` (`baseline-profile-v1-*`). In parallel from the start, `macrobenchmark-build` restores the latest `main`-cached `baseline-profile` (falling back gracefully to library baseline profiles if the cache is cold), compiles and R8-minifies `:app:benchmark` and `:macrobenchmark:benchmark` once, and uploads `macrobenchmark-apks` (1-day retention). On PRs and `merge_group` (`smoke_mode: true`), 4 balanced prebuilt-APK shards (`tab-switching`, `streaming`, `heavy-chat-scroll`, and `startup-pty-newtab`) run all macrobenchmark `@Test` methods with `iterations = 1` and trimmed inner scroll/tab repeats (`--smoke`, `MacrobenchmarkSmokeConfig.kt`), verifying harness/metrics/JSON output while skipping `macrobenchmark-report` and Perfetto trace uploads. On `main_benchmarks.yml` and full `main_release.yml` runs (`smoke_mode: false`), 4 parallel prebuilt-APK shards (`tab-switching`, `heavy-chat-scroll`, `baseline-profile-benchmarks`, and `stream-pty-newtab-startup`) run full 3-iteration measurements via `adb install` + `adb shell am instrument` (`--skip-profile-gen`, no Gradle or JDK setup), and `macrobenchmark-report` merges the outputs alongside `baseline-profile`. A completeness unit test in `infra/tests/test_benchmarks.py` verifies every `BaselineProfileGenerator` and macrobenchmark class/method is assigned to exactly one shard in both full and smoke modes. Trends from `main` are published at <https://appevol.github.io/agents-term/macrobenchmarks.html>.
- **Harness guard (`BenchmarkHarnessGuardTest.kt`):** Runs in unit tests to verify benchmark fixtures and hooks stay valid without regressing production behavior.

### Perfetto Traces from CI Tests

Every CI run captures Perfetto traces (7-day artifact retention, uploaded even on failure) and publishes the latest `main` traces for one-click viewing in Perfetto UI (no download or sign-in) at <https://appevol.github.io/agents-term/traces/>:

| Artifact | Source Suite | How It Is Captured |
| --- | --- | --- |
| `daemon-traces-rust-tests` | `daemon/tests/` | Test helpers pass `serve --trace-dir` (set `AGENTSTERM_TEST_TRACE_DIR=<dir>` locally). |
| `daemon-traces-docker-vm-<target>` | `e2e/docker-vm/` (per distro) | VM polls `agentsterm-daemon trace start` every 2s so restarted daemons re-attach (set `E2E_TRACE_DIR=<dir>` locally). |
| `daemon-traces-android-e2e` | Real-VM daemon in `android-e2e-real-vm` | Same as the Linux VM suite (`daemon-trace-suite-id: android-e2e`). |
| `daemon-traces-release-apk-e2e` | Real-VM daemon in `release-apk-e2e` | Same as the Linux VM suite. |
| `app-traces-android-e2e` | `android-e2e` (prebuilt `am instrument`) | `adb shell perfetto` 24 MB ring buffer around the Compose/mock-daemon shard (merged under `app-android-e2e` on `/traces/`). |
| `app-traces-android-e2e-real-vm` | `android-e2e-real-vm` (prebuilt `am instrument`) | `adb shell perfetto` 24 MB ring buffer around `RealVmDockerE2ETest` (merged under `app-android-e2e` on `/traces/`). |
| `app-traces-release-apk-e2e` | `e2e/release-apk/` (`:app:releaseE2e`) | `adb shell perfetto` 24 MB ring buffer around the Release APK E2E suite. |
| `app-traces-macrobenchmark-<shard>` | Prebuilt `am instrument` (`tab-switching`, `heavy-chat-scroll`, `baseline-profile-benchmarks`, `stream-pty-newtab-startup`) | Full Perfetto + Jetpack Compose composable tracing (`TraceSectionMetric`), merged under `app-macrobenchmark` on `/traces/`. |
| `app-traces-microbenchmark-<shard>` | Prebuilt `am instrument` (`streaming-state`, `ui-tree`, `pty-terminal`, `markdown`) | `MicrobenchmarkConfig(traceAppTagEnabled = true)` capturing `core-data` / UI-tree / `core-terminal` / `core-markdown` sections (uploaded on `main` pushes/dispatches, merged under `app-microbenchmark` on `/traces/`). |

For recording live Perfetto traces manually and adding trace probes, see [Tracing the VM Daemon](development.md#tracing-the-vm-daemon-perfetto) and [Tracing the Android App](development.md#tracing-the-android-app-perfetto).

---

## CI, Infra, & Viewer Script Tests

Always run locally when editing `scripts/`, `infra/`, or `artifact-viewer/`:

```bash
python3 -W error::ResourceWarning -m unittest discover -s scripts/tests -v
python3 -W error::ResourceWarning -m unittest discover -s infra/tests -t . -v
python3 -W error::ResourceWarning -m unittest discover -s artifact-viewer/tests -t . -v
```

These run in the path-gated `python-tooling-tests` CI job (skipped on pure Kotlin, theme, Rust daemon, docs, contract, and spec changes that do not touch tooling/CI/config/build files read by Python tests) and hard-block PR merges via `ci-gate`.

---

## CI Pipeline, Gating, Retries, & Reporting

GitHub Actions orchestration is split into four top-level workflows — [`.github/workflows/batch_submit_queue.yml`](../.github/workflows/batch_submit_queue.yml) (`pull_request` fast `static-checks` only, plus full `merge_group` verification, cancelling superseded runs), [`.github/workflows/main_release.yml`](../.github/workflows/main_release.yml) (`push` to `main` publishing, reusing verified `merge_group` artifacts when safe, plus a daily `schedule` full-verification run), [`.github/workflows/warm-caches.yml`](../.github/workflows/warm-caches.yml) (the only writer of shared caches, see "CI Caches"), and [`.github/workflows/main_benchmarks.yml`](../.github/workflows/main_benchmarks.yml) (continuous `main` micro/macrobenchmark runs on Android path pushes and a 3x daily `schedule`, overlaying results onto GitHub Pages via `overlay-pages`) — delegating to reusable workflows (`_verification-and-tooling.yml`, `_daemon.yml`, `_android-benchmarks.yml`, `_pages.yml`, `_release.yml`), shared composite actions under `.github/actions/`, and domain-organized Python automation in `infra/`.

### Job Topology & Change-Aware Gating

1. **Always-run jobs:** `static-checks` (which also runs `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo clippy --all-targets --all-features -- -D warnings`, and `cargo-deny`) runs on every `pull_request`, `merge_group`, push to `main`, and manual dispatch. On `pull_request`, `batch_submit_queue.yml` runs only `static-checks` and skips `change-check`, heavy verification jobs, `allure-report`, `ci-gate`, and `ci-timing-report` so open PRs get fast lint/format/PR-body attribution feedback (~1.5 min) without duplicating full CI before `merge_group`. On `merge_group`, push to `main`, and manual dispatch, `change-check` and `allure-report` always run; `allure-report` runs with `if: always() && !cancelled()` (and `!= 'pull_request'` in `batch_submit_queue.yml`) and is **non-blocking** (excluded from `ci-gate` so reporting hiccups never block merges; `publish-pages` on `main` still waits on `allure-report`). Inside `verification-and-tooling`, both `python-tooling-tests` and `tla-verification` are path-gated: `python-tooling-tests` runs on Python/tooling/CI/config/build/E2E-test paths (failing closed on unknown root files, `android/app/build.gradle.kts`, `android/app/src/androidTest/`, `android/benchmarks/`, `daemon/installer/`, `daemon/src/release_signing.pub`, `daemon/build-hash-inputs.txt`, non-diff-routable events, or `force_daemon_tests`, and skipping on pure Kotlin/theme/Rust/docs/contract/spec changes), and `tla-verification` runs when `specs/tla/`, `scripts/run-tla-checks.sh`, `_verification-and-tooling.yml`, `infra/policy/`, non-diff-routable events, or `force_daemon_tests` trigger it.
2. **Parallel Android & Daemon DAG:** After `change-check` completes, all independent build and test lanes fan out immediately:
   - **Daemon split:** When daemon tests are needed, `rust-daemon-build-and-test` runs unit/integration tests while `rust-daemon-musl-build` compiles static `x86_64` and `aarch64` musl release binaries in parallel (only when `binary_changed == 'true'`; otherwise `change-check` uploads verified cached `daemon-binaries` and `rust-daemon-musl-build` is skipped). `rust-daemon-vm-e2e` (7 distros packed into 3 runner buckets), `android-e2e-real-vm`, and `release-apk-e2e` depend on `rust-daemon-musl-build` (and `change-check` / their APK build job), not on `rust-daemon-build-and-test`.
   - **Android build/lint split:** `android-build-and-unit` (Compose stability, unit tests, multi-ABI debug APK, `--skip-lint`), `android-lint` (`lintAllDebug`), and `android-dependency-health` (`buildHealthDebug`, `:microbenchmark:projectHealth`) run in parallel.
   - **Prebuilt APK fan-out:** `android-e2e-build` (`x86_64`-only) uploads `android-e2e-apks` for `android-e2e` (Compose & mock daemon, no Docker VM) and `android-e2e-real-vm` (`RealVmDockerE2ETest` + Docker VM + `daemon-binaries`). `release-apk-e2e-build` (all ABIs, R8-minified, verifies `mapping.txt`) uploads `release-e2e-apks` for `release-apk-e2e` (Docker VM + `daemon-binaries`). In `_android-benchmarks.yml`, `baseline-profile-build` uploads `baseline-profile-apks` for 3 balanced `BaselineProfileGenerator` shards (`baseline-profile-merge` merges, uploads `baseline-profile`, and caches it on `main`). In parallel, `microbenchmark-build` and `macrobenchmark-build` (`x86_64`-only, restoring the cached profile with cold fallback) upload prebuilt APKs for either fast smoke shards (`smoke_mode: true` in `batch_submit_queue.yml`: 1 `dryRunMode` micro shard and 4 single-iteration macro shards, skipping report/trace uploads) or full measurement shards (`smoke_mode: false` in `main_benchmarks.yml` and fallback `main_release.yml`: 4 micro shards + `microbenchmark-report`, 4 macro shards + `macrobenchmark-report`). All prebuilt-APK emulator shards set `skip-android-setup: 'true'` and execute via `adb install` + `adb shell am instrument`.
3. **Change-aware component routing:** `change-check` (`python3 -m infra change-check`) uses fail-closed path classification and signed `latest` release binary verification:
   - **Daemon binaries & suites:** On PRs, `merge_group`, and `push` to `main`, unchanged daemon binaries are verified and reused, skipping `rust-daemon-build-and-test`, `rust-daemon-musl-build`, `rust-daemon-fuzz`, `rust-daemon-anneal`, `installer-tests`, and `linux-vm-e2e` unless their test/fuzz/spec/harness paths changed (or `force_daemon_tests` is set). Manual `workflow_dispatch` runs on `main` always compile fresh daemon binaries (with parallel dual-target musl builds and concurrent libFuzzer execution).
   - **Docs-only fast path:** Changes touching only `docs/` and top-level `*.md` (excluding `docs/live-debugging.md`, `docs/agents_debugging_tips.md`, and `docs/reminders.md`, which `daemon/build.rs` embeds) skip daemon builds, `verification-and-tooling`, Android builds, E2E, benchmarks, release, and Pages overwrite on PRs, `merge_group`, and `push` to `main`.
   - **Non-Android tooling fast path:** Changes restricted to the explicit non-Android allowlist (`install_deps.sh`, non-Android `scripts/`, `artifact-viewer/`, `daemon/installer/`, `e2e/docker-vm/` tests, non-trace `specs/tla/`, `specs/anneal/`, `infra/reporting/`) skip Android jobs when the daemon binary is unchanged.
   - **Theme-only fast path:** On PRs and `merge_group` (when daemon binaries are unchanged and not `schedule`/`workflow_dispatch`/`force_daemon_tests`), changes restricted to `android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/` (excluding `ThemeArtworkBenchmarks.kt`), `android/core/ui/src/test/java/com/appevol/agentsterm/ui/theme/`, `android/app/src/test/java/com/appevol/agentsterm/ui/theme/`, `android/app/src/test/snapshots/chrome/`, `android/app/src/test/java/com/appevol/agentsterm/ui/AccessibilityAuditTest.kt`, and non-embedded docs still run `static-checks`, `android-build-and-unit` (`ChromeGoldenTest`, `AccessibilityAuditTest`, `ThemeEncapsulationTest`, Compose stability), `android-lint`, and `android-dependency-health`, while skipping `android-e2e*`, `release-apk-e2e*`, `android-benchmarks`, and `python-tooling-tests`. On `push` to `main`, `change-check` reuses that verified `merge_group` run (including its uploaded `daemon-binaries`, without requiring E2E or `baseline-profile`) and falls back to full verification if reuse is unavailable.
   - **Daemon-only PRs & microbenchmark routing:** On PRs and `merge_group` that change only `daemon/` / `rust-toolchain.toml` (no Android/Gradle/contract/workflow changes), `android-build-and-unit`, `android-lint`, `android-dependency-health`, `android-e2e-build`/`android-e2e`/`android-e2e-real-vm`, and `release-apk-e2e-build`/`release-apk-e2e` still run against the new daemon, while offline `android-benchmarks` are skipped. Microbenchmarks are also skipped on PRs, `merge_group`, and `push` to `main` when changes only touch modules outside `:microbenchmark`'s dependency graph (including `feature/reminders`), with `_pages.yml` carrying forward the previously published microbenchmark dashboard data.
   - **Merge-queue reuse on `main`:** On `push` to `main` (when not `force_daemon_tests`, and not `docs_only`), `change-check` looks up the passing `merge_group` run for the exact commit SHA (`gh-readonly-queue/main/*`), validates all required jobs and artifacts, and skips duplicate verification. `package-debug-apk` runs `build-android-unit --apk-only` to produce the pinned `app-debug-apk`, while `allure-report`, `_pages.yml`, and `_release.yml` reuse verified artifacts from the `merge_group` run (`_release.yml` also caches reused `baseline-profile` artifacts at `android/app/build/generated/ci-baseline-profile` or restores the latest main-cached profile on daemon-only pushes).
4. **Hard merge gate (`ci-gate` / `All Required CI Checks`):** Runs `python3 -m infra ci-gate` (`infra/policy/ci_gate.py`) across all 17 gated jobs (`static-checks`, `verification-and-tooling`, `change-check`, `rust-daemon-build-and-test`, `rust-daemon-musl-build`, `rust-daemon-checks`, `rust-daemon-vm-e2e`, `android-build-and-unit`, `android-lint`, `android-dependency-health`, `android-e2e-build`, `android-e2e`, `android-e2e-real-vm`, `release-apk-e2e-build`, `release-apk-e2e`, `android-benchmarks`, and `cache-warming`), plus `package-debug-apk` in `main_release.yml`, requiring each applicable job to succeed and permitting skips only when the corresponding `change-check` outputs explicitly allow it. Reporting and post-gate jobs (`allure-report`, `publish-pages`, `release`, `ci-timing-report`) do not block `ci-gate`.

### CI Caches

- **One writer:** `warm-caches.yml` runs on `main` daily, by hand, and on pushes that touch a file defining a cache key or pinned tool. It saves the Gradle, Robolectric, Cargo, fuzz, Anneal, emulator image, and tool caches. Every other workflow restores them read-only.
- **Exceptions:** the rolling `baseline-profile-v1-*` entry, which passes a generated profile to later builds, and the `cargo-mutants` binary used only by `rust-mutants.yml`.
- **After a dependency bump:** until the warm run finishes (or if it fails), other runs use the previous Gradle entry and download only the difference. Exact-key caches (Cargo, pinned tools) are rebuilt or downloaded in each job instead.
- **Failures:** a failed warm run does not block merges, because stale caches make builds slower, not wrong. `warm-caches-watch.yml` retries it once, opens an issue if the retry fails, and closes the issue after the next success. Pull requests that change the warming workflows or the setup actions they use must pass a trial run that saves nothing during `merge_group` (`cache-warming` in `batch_submit_queue.yml`).
- **Adding a cache:** restore it with `actions/cache/restore` where it is used and save it from `_warm-caches.yml` with the same key and path. `scripts/tests/test_supply_chain_invariants.py` enforces both rules.
- **Pruning:** after a successful warm run, the `prune` job in `warm-caches.yml` deletes caches unused for 24 hours. As a backstop, GitHub removes entries unused for 7 days and, above the repository's 10 GB limit, the least recently used ones. Check the total with `gh api repos/AppEvol/agents-term/actions/cache/usage`.

### Isolated Retry Policy

After a completed suite has failed test cases, CI (`infra/retry.py`, `python3 -m infra native-retries`, `python3 -m infra android-retries`) reruns each failed case individually on the same matrix variant:

- **Recovery rule:** Two consecutive isolated passes within five retries recover a flaky case.
- **Hard failures:** Missing results, incomplete suites, compilation errors, and infrastructure failures never recover and always block the job.
- **Visibility:** Each test counts once per variant, while first-run failures and isolated retry attempts remain visible in Allure 3 and the flakiness dashboard (<https://appevol.github.io/agents-term/flakiness.html>).

### Unified Test Reporting (Allure 3)

Allure 3 (`allure@3.33.0`, configured in [`config/allure/allurerc.json`](../config/allure/allurerc.json)) aggregates results across all Android, Rust, installer, Docker VM, and Python suites:

- `allure-report` runs with `if: always() && !cancelled()` so failing runs still generate a diagnostic single-file report (`allure-report` artifact, 30-day retention) and write a per-suite summary table to `$GITHUB_STEP_SUMMARY`. It is intentionally outside `ci-gate` so reporting failures do not block merges.
- On `main`, `publish-pages` updates the 30-run trend history (`history.jsonl`) and deploys the live dashboard and README SVG badges to <https://appevol.github.io/agents-term/>.
- To generate and open a local Allure 3 report (requires Node.js >= 22.18):

  ```bash
  python3 -m infra report --open
  ```

### CI Timing & Runtime Health

- **Expected wall-clock timings (happy path):**
  - **Open PR static check (`pull_request` in `batch_submit_queue.yml`):** ~1.5 min (`static-checks` only; heavy checks skip so PRs can be queued right away).
  - **`merge_group` code batch (`batch_submit_queue.yml`, up to 5 concurrent PRs):** ~11–13 min (~13–15 min total from fresh PR push to merge).
  - **`Main Release` APK publish (`main_release.yml` with `merge_group` reuse):** ~5.5–6.5 min after merge (~17–19 min from queueing PRs to a downloadable APK; add ~2–3 min when `official_release == version`, or ~16–17 min when no reusable `merge_group` run is found).
  - **Docs-only fast path:** ~1.5–2 min per run.
- **Per-run Gantt (`ci-timing-report`):** Runs at the end of every workflow run (non-blocking), writes a Gantt chart and critical-path breakdown to the run summary, and uploads `timing.json` as the `ci-timing` artifact (90-day retention):

```bash
gh run download <run-id> -n ci-timing -D /tmp/ci-timing
python3 -m infra ci-timing --run-id <run-id> --output-dir /tmp/ci-timing
```

- **Rolling 5-run CI average (`python3 -m infra ci-runtime`):** Published on every `main` Pages deploy (`_pages.yml`) and daily sync (`sync-test-roi.yml`) as `badges/ci-runtime.svg` (displayed on the README), `ci-runtime.json`, and <https://appevol.github.io/agents-term/ci-runtime.html>. Averages pre-gate wall-clock execution duration across the last 5 completed code CI runs (excluding post-gate Pages/Release/timing jobs and `main` concurrency-queue wait).

---

## Related Docs

- [Development & Releases](development.md) — Local toolchains, emulator setup, live Perfetto tracing, APK builds, and verified releases
- [Architecture](architecture.md) — System topology, `$HOME/.agents-term/` layout, and `infra/` / `scripts/` structure
- [Interactive PTY Architecture](pty-architecture.md) — PTY daemon/JNI architecture and PTY-specific test matrix
- [Live Debugging](live-debugging.md) — Inspecting and driving the live phone app via `agents_term_app_cli`
- [TLA+ Specs README](../specs/tla/README.md) — Formal TLA+ models and TLC configurations
- [Anneal Specs README](../specs/anneal/README.md) — Formal Lean 4 MIR proofs for Rust daemon modules
- [Docker VM E2E README](../e2e/docker-vm/README.md) — Multi-distro Linux Docker VM test harness
