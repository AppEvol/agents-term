# AgentsTerm Architecture

This document records the core architectural principles and target filesystem layout for the AgentsTerm VM environment.

> **Guiding Principle:** Specific filenames, subfolder layouts, and serialization formats below may evolve over time. What stays constant is the core goal: **consolidate all AgentsTerm-related files and data on the VM under a single folder (`$HOME/.agents-term/`), with a clear layout convention and an explicit protocol for reading, writing, and modifying them.**

## High-Level Topology

```text
Android App ──HTTP/WS (Tailscale)──▶ agentsterm-daemon (Rust) ──spawns──▶ Coding Agents / Shell
                                              ▲
                                              │ localhost HTTP
                                     agents_term_app_cli (read/control bridge)
```

- **Android client (`app/`):** Connects over Tailscale to the VM daemon via REST + WebSocket using bearer token authentication. Includes an opt-in interactive PTY terminal backed by `libghostty-vt` (see [Interactive PTY Architecture](pty-architecture.md)).
- **VM daemon (`daemon-rs/`):** Single static Rust binary (`agentsterm-daemon`) that owns tab lifecycle, message persistence, agent process execution, interactive Linux PTY sessions, uploaded debug dumps, and the app-inspection/control bridge.
- **VM CLI (`agents_term_app_cli`):** Symlink to `agentsterm-daemon` (dispatched via `argv[0]`) so agents running on the VM can inspect or drive the connected Android app through the daemon without duplicating binaries.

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
├── debug-dumps/                   # mode 0700 — uploaded Android debug bundles
│   ├── <timestamp>_<dumpId>/
│   └── latest -> <timestamp>_<dumpId>
├── traces/                        # Perfetto traces saved by `agentsterm-daemon trace start`
├── tmp/                           # ephemeral CLI outputs (e.g. default screenshots) & staging
└── agents_tabs/                   # mode 0700 — tab index & per-tab state
    ├── workspace.json             # schemaVersion, activeTabId
    ├── tabs.jsonl                 # current snapshot: 1 compact JSON object per open/closed tab
    └── <tab_id>/                  # per-tab folder; removed when closed tab expires
        ├── messages.json          # normalized AgentsTerm chat history for this tab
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

### Why Architectural Enforcement (Not OS Sandboxing)

`agentsterm-daemon` and the coding agents it spawns run under the **same Linux user (UID)** so that:

- Zero-root SSH bootstrap and `systemd --user` work without `sudo`.
- Agents retain normal access to user repositories, SSH keys, git config, and CLI credentials.

Under a single UID, POSIX mode bits (such as `chmod 0500`) cannot enforce a hard boundary against same-UID child processes (and would block the daemon itself), while user/mount-namespace read-only bind mounts break setuid tools like `sudo` inside agent tabs and fail on restricted kernels.

Instead, single-writer integrity is enforced through concrete engineering invariants:

1. **Daemon-only writes in code:** No CLI subcommand or helper may write to `$HOME/.agents-term/`. In particular, `agents_term_app_cli` and `agentsterm-daemon artifact` must use read-only config loading and never create or rewrite `config.json`.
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
  - `messages.json` — Normalized AgentsTerm chat history for that tab; streaming updates rewrite only this tab's file.
  - Optional diagnostic/trajectory artifacts (e.g., raw CLI stdout/stderr stream logs and references to the underlying CLI's native session/trajectory via `sessionRef`).
  - **Lifecycle pruning:** When a closed tab ages past retention (24 hours or >50 archived tabs), deleting `agents_tabs/<tab_id>/` reclaims all of its storage in one operation.

---

## CI

GitHub Actions orchestration lives in [`.github/workflows/ci.yml`](https://github.com/AppEvol/agents-term/blob/main/.github/workflows/ci.yml) and stays intentionally lean: YAML defines job wiring, caches, artifact handoffs, permissions, and environment variables, while non-trivial shell logic lives in standalone executable scripts (`chmod +x`, `#!/usr/bin/env bash`, `set -euo pipefail`).

### Script & Infrastructure Utilities Layout (`infra/`, `scripts/`, `scripts/ci/`)

- **`infra/` — Stdlib-only Python 3 package for CI automation, test runners, retries, Allure 3 reporting, and analytics:**
  - `infra/ci/` — Core CI automation modules (`cleanup_releases.py` for pruning non-major GitHub Releases older than 48 hours, `daemon_traces.py` for staging the daemon's Perfetto traces and their one-click Perfetto UI index page into the GitHub Pages bundle, and `benchmarks.py` for parsing Jetpack Microbenchmark `*-benchmarkData.json` outputs, rendering step-summary delta tables, and maintaining rolling `benchmark-history.jsonl` trends).
  - `infra/process.py` — Streaming subprocess execution and checkout/VM-wide `flock` serialization.
  - `infra/retry.py` — Shared isolated-retry policy (two consecutive isolated passes within five retries to recover).
  - `infra/runners/` — Python `unittest` (`unittest_runner.py`), Rust `cargo test` (`cargo_runner.py`), native isolated-retry CI runner (`native_retries.py`), Android Gradle retry runner (`android_retries.py`), Android emulator E2E setup/execution (`android_e2e.py`), and Android Jetpack Microbenchmark execution (`android_microbenchmark.py`).
  - `infra/reporters/` — Allure 3 JSON result model (`allure_model.py`), JUnit XML + Roborazzi golden diff converter (`junit_converter.py`), shard merger + retry folding (`merger.py`), Markdown step summaries (`markdown.py`), flakiness HTML page (`flakiness.py`), microbenchmark performance dashboard HTML page (`benchmarks_page.py`), Allure 3 CLI installer/report builder (`allure_cli.py`), and the CI report pipeline (`ci_report.py`).
  - `infra/analytics/` — Suite/retry metric aggregation (`metrics.py`), JSONL trend history filtering/capping & per-test flakiness stats (`history.py`), and self-hosted SVG metric badges + `metrics.json` (`badges.py`).
  - `infra/tests/` — Unit tests for `infra` and its thin `scripts/` entrypoints, executed in CI via `script-tests` and required by `ci-gate`.
- **`scripts/` — Shared & local-development runnable entrypoints:** Reusable helpers that developers and CI both invoke directly from the repository root:
  - `scripts/static-checks.sh` — Runs `ruff`, `ty`, `vulture`, `ktfmt`, `detekt`, `shellcheck`, and `actionlint` using pinned cached binaries.
  - `scripts/daemon-build-hash.py` — Computes the 40-character `AGENTSTERM_BUILD_HASH` matching `daemon-rs/build.rs`.
  - `scripts/ensure-debug-keystore.sh` — Ensures `debug.keystore` exists (from `DEBUG_KEYSTORE_BASE64`, `debug.keystore.base64`, or `keytool`).
  - `scripts/install-android-sdk.sh` — Accepts Android SDK licenses and installs the required platform and build-tools via `sdkmanager`.
  - `scripts/allure_results.py`, `scripts/native_test_retries.py`, `scripts/android_test_retries.py`, `scripts/allure-report.py` — Thin Python entrypoints delegating to `infra` for emitting Allure 3 results, running isolated retries, and building/opening local Allure 3 HTML reports (`allure@3.33.0`, Node.js >= 22.18, `allurerc.json`).
- **`scripts/ci/` — CI-only workflow scripts (snake_case):** Scripts tied to GitHub Actions runners, `GITHUB_OUTPUT` / `GITHUB_ENV` / `GITHUB_STEP_SUMMARY`, or GitHub Release publishing:
  - `scripts/ci/daemon_change_check.sh` — On non-publishing runs (PRs, merge queue, non-`main` dispatches), verifies whether signed prebuilt `latest` daemon binaries match the current source hash; on `main` release runs, forces fresh compilation; and classifies changed files (daemon tests, installer tests, Linux VM E2E harness, docs-only PRs).
  - `scripts/ci/setup_rust_toolchain.sh` & `scripts/ci/build_rust_daemon.sh` — Installs Rust musl targets, cross-compiles static `x86_64`/`aarch64` daemon binaries, writes `.sha256` checksums, and verifies the embedded build hash.
  - `scripts/ci/build_and_unit_test.sh` — Computes APK version metadata and pinned `AGENTSTERM_DAEMON_RELEASE_BASE_URL` for `main` release builds, then runs Android Lint, unit tests, and debug/test APK assembly.
  - `scripts/ci/stage_daemon_binary.sh` — Stages the downloaded `x86_64` daemon binary for the multi-distro Linux VM E2E matrix.
  - `scripts/ci/enable_kvm.sh`, `scripts/ci/set_build_version_env.sh`, `scripts/ci/start_docker_vm.sh`, `scripts/ci/stop_docker_vm.sh`, and `scripts/ci/run_android_e2e.py` (thin entrypoint into `infra.runners.android_e2e`) — Manages runner KVM permissions, Docker E2E VM lifecycle, and Android emulator instrumented tests.
  - `scripts/ci/run_android_microbenchmark.py` & `scripts/ci/process_benchmarks.py` — Thin entrypoints into `infra.runners.android_microbenchmark` and `infra.ci.benchmarks` that execute `:microbenchmark:connectedReleaseAndroidTest` (sources under `app/src/test/microbenchmark/`), emit Allure 3 results, normalize Jetpack `*-benchmarkData.json` into `benchmarks.json` + rolling `benchmark-history.jsonl`, write baseline delta summaries to `$GITHUB_STEP_SUMMARY`, and stage benchmark JSON for GitHub Pages.
  - `scripts/ci/generate_allure_report.py` — Thin entrypoint into `infra.reporters.ci_report` that merges downloaded `allure-results-*` artifacts with GitHub Actions `environment.properties` and `executor.json`, appends a per-suite Markdown summary table to `$GITHUB_STEP_SUMMARY`, and builds the single-file Allure 3 HTML report.
  - `scripts/ci/stage_daemon_traces.py` — Thin entrypoint into `infra.ci.daemon_traces` that copies the downloaded `daemon-traces-*` artifacts into the Pages bundle under `/traces/`, carries over suites the run did not record from the published site, and writes the index page of "Open in Perfetto" links.
  - `scripts/ci/ci_gate.sh` — Evaluates all required and conditionally-skipped job outcomes for the `All Required CI Checks` branch-protection gate.
  - `scripts/ci/publish_versioned_releases.sh` — Signs daemon checksums via the `main`-only `release-signing` environment, creates versioned `main` releases (`v<version>`), and updates the rolling `latest` tag/release alias.
  - `scripts/ci/cleanup_old_releases.py` — Thin entrypoint into `infra.ci.cleanup_releases`, invoked daily by `.github/workflows/cleanup-old-releases.yml` to delete non-major CI releases (and their git tags) older than 48 hours while preserving major/minor releases (`v0.3`, `v0.4`, ...), `latest`, and the current GitHub Latest release.
- **`scripts/tests/` — Script unit tests:** Fast `unittest` coverage for the CI/local shell scripts, executed unconditionally alongside `infra/tests/` in CI via the `script-tests` job and hard-required by `ci-gate`.

### Job Topology & Gating

1. **Always-run checks:** `static-checks`, `script-tests`, `daemon-change-check`, and `allure-report` run on every pull request, merge queue group (`merge_group`), push to `main`, and manual dispatch.
2. **Change-aware daemon checks:** On non-publishing runs (pull requests, merge queue, and non-`main` dispatches), when `daemon-change-check` verifies that the signed `latest` GitHub Release binaries already match `scripts/daemon-build-hash.py`, it reuses them as the `daemon-binaries` artifact and skips `rust-daemon-build-and-test`, `installer-tests`, and `docker-vm-e2e` unless their test paths or shared runner changed or `force_daemon_tests` is enabled. On `main` release runs (`push` or `workflow_dispatch` on `main`), `daemon-change-check` always forces fresh compilation from the checked-out commit.
3. **Documentation-only fast path:** Pull requests (and their merge queue runs) that modify only `docs/` or top-level Markdown files (excluding the daemon-embedded docs `docs/live-debugging.md` and `docs/agents_debugging_tips.md`) skip `build-and-unit-test` and `e2e-tests`; pushes to `main` and manual runs always build so releases stay verifiable.
4. **Branch-protection gate & publishing:** `ci-gate` ("All Required CI Checks") checks out the repository and runs `scripts/ci/ci_gate.sh` to enforce that all required jobs (including `allure-report`) succeeded and optional jobs were only skipped when permitted. On green `main` pushes/dispatches, `publish-apk` runs `scripts/ci/publish_versioned_releases.sh` using freshly compiled daemon binaries and the `main`-only `release-signing` environment; non-`main` branches never receive `contents: write` and deliver preview APKs/daemons as read-only workflow artifacts.

### Test Reporting (Allure 3)

Allure 3 (`allure@3.33.0`, configured via [`allurerc.json`](https://github.com/AppEvol/agents-term/blob/main/allurerc.json)) produces a unified interactive test report across every test suite in CI and locally:

- **Per-suite result emission (zero extra test dependencies):**
  - **Android Unit Tests** (`build-and-unit-test`) & **Android Instrumented E2E** (`e2e-tests`): `scripts/allure_results.py junit` converts Gradle JUnit XML reports and automatically attaches matching Roborazzi `*_compare.png` / `*_actual.png` diffs on `MarkdownGoldenTest` failures.
  - **Rust VM Daemon** (`rust-daemon-build-and-test`): `scripts/native_test_retries.py cargo` runs all Cargo test targets and records individual tests, panic traces, and captured output.
  - **Daemon Installer Tests** (`installer-tests`, Python 3.11 & 3.13), **Linux VM E2E Matrix** (`docker-vm-e2e`, 7 Linux distros), and **CI & Utility Script Tests** (`script-tests`): `scripts/native_test_retries.py unittest` wraps `unittest` discovery with `-W error::ResourceWarning`. Matrix shards use unique artifact names (`allure-results-installer-py-<ver>`, `allure-results-docker-vm-<target>`), distinct `suite`/`parameters`, and per-shard `historyId`/`testCaseId` so Allure 3 displays every shard separately instead of collapsing them as retries.
- After a completed suite fails, CI reruns each failed case individually on the same matrix variant. Two consecutive isolated passes within five retries recover the case. Missing results, incomplete suites, and build or infrastructure errors block the job. The merge gate and APK publishing use the job verdict.
- Each test counts once per variant. The first failure and isolated attempts remain available in the report. First-run failures measure suite reliability, and recoveries show how often retries allowed the job to proceed.
- **CI report aggregation (`allure-report` job):** Runs with `if: always() && !cancelled()` so failing test runs still produce a full diagnostic report. It downloads all `allure-results-*` artifacts, runs `scripts/ci/generate_allure_report.py` to write a per-suite Markdown summary table to `$GITHUB_STEP_SUMMARY`, builds a self-contained single-file Allure 3 Awesome report (`allure-report/index.html`, using Node.js 22 and cached `~/.cache/agentsterm-allure`), generates self-hosted SVG metric badges (`allure-report/badges/*.svg`) and `allure-report/metrics.json`, and uploads the `allure-report` artifact (30-day retention).
- **Hosted Dashboard & README Metrics (`publish-allure-pages` job):** On `push` and `workflow_dispatch` runs on `main`, `scripts/ci/generate_allure_report.py` restores the previously published `history.jsonl` (capped at the last 30 runs) so Allure 3 renders multi-run trend charts via `historyPath`, and `publish-allure-pages` deploys `allure-report/` to GitHub Pages (`https://appevol.github.io/agents-term/`). The repository `README.md` embeds the deployed SVG badges (`badges/tests.svg`, `badges/pass-rate.svg`, `badges/suites.svg`, `badges/duration.svg`) linking straight to the live dashboard. (Requires one-time GitHub repo setup: **Settings → Pages → Build and deployment → Source: GitHub Actions**.)
- **Local usage:** After running local tests (for example `gradle :app:testDebugUnitTest` or emitting results into `allure-results/`), generate and open the report with Node.js >= 22.18:

```sh
scripts/allure-report.py --open
```

### Verification

Run locally before pushing CI or script changes:

```sh
python3 -W error::ResourceWarning -m unittest discover -s scripts/tests -v
python3 -W error::ResourceWarning -m unittest discover -s infra/tests -t . -v
scripts/static-checks.sh
```

Note that `scripts/static-checks.sh` runs `shellcheck` over `git ls-files '*.sh'` (so stage new shell scripts with `git add` before running it) and `actionlint` over `.github/workflows/*.yml`.

---

## Related Docs

- [Interactive PTY Architecture](pty-architecture.md) — opt-in PTY daemon subsystem, WebSocket replay protocol, `libghostty-vt` JNI bridge, and mobile terminal UI
- [Daemon API Contract](daemon-api.md) — HTTP and WebSocket endpoints served by `agentsterm-daemon`
- [VM Daemon Setup & Operations](vm-daemon.md) — installation, service lifecycle, and CLI commands
- [Development, Testing & Releases](development.md) — local build toolchains, static checks, and test suites
