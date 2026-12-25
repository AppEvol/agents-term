# Repository Agent Rules

## Git Commits and Attribution

- All commits must be authored and committed solely under the repository's configured git account (`git config user.name` and `git config user.email`).
- Do **not** include the names or attribution of AI agents (for example, Claude, Antigravity, Codex, Gemini, etc.) anywhere in commit metadata, commit messages, or pull request descriptions.
- Specifically:
  - Run plain `git commit` without overriding author or committer identity (`--author`, `-c user.name=...`, `-c user.email=...`, `GIT_AUTHOR_*`, or `GIT_COMMITTER_*`).
  - Do not modify `user.name` or `user.email` in git config.
  - Do not add `Co-Authored-By:` trailers, "Generated with ..." notices, or any other agent attribution lines.

## Finding Code

- Read "Repository Folder Structure" and "Commonly Confused Names" in `docs/architecture.md` before searching: they map every Gradle module and daemon directory, and tell apart names that look alike.
- Gradle modules are named after their directory: `android/core/sync` is `:core-sync`. Run a test in the module that contains it, not in `:app`.
- When you move or rename a file, update the docs that mention it; `scripts/check_doc_links.py` checks them.

## Toolchain Dependencies

- Before starting work in this repository, run `./install_deps.sh --check` from the repository root. It needs no root, changes nothing, and exits non-zero when a required toolchain (JDK, Rust with the musl targets, Gradle, Android SDK, and the base tools) is missing.
- If the check fails, stop and ask the user to run `sudo ./install_deps.sh`, then run the check again. Do not work around a missing toolchain (for example by building in Docker), and do not push changes whose tests you could not run for that reason.
- The check also reports whether the Android emulator is set up. It is optional (it needs x86_64 with KVM) and does not fail the check. Use it to run the instrumented tests or to try an app change without the user's phone; see "Running the Emulator" in `docs/development.md`.
- If the check passes but notes that `ANDROID_HOME` or `~/.cargo/bin` is not set in your shell, export them as the note says before running `gradle` or `cargo`.
- The app's unit tests run on Java 21 even when the default JDK is older: Gradle picks an installed JDK 21 or downloads one into `~/.gradle/jdks` on the first run. Do not switch the default JDK or set `JAVA_HOME` to work around a test failure.
- When CI starts using a different tool or version (`.github/workflows/batch_submit_queue.yml` and `.github/workflows/main_release.yml`), update the versions at the top of `install_deps.sh` in the same change.

## Workflow

- Before starting significant work that changes code in this repository (a new feature, a refactor, a change to the app ↔ daemon contract, or anything touching several components), brief the user on the architecture of the change — what will change, where, and the main trade-offs — and wait for their confirmation before implementing it. Small, contained fixes and documentation-only changes do not need this step.
- After the dependency check passes, check the shared hooks from any worktree. Run this at the start of each task. If either hook is missing or lacks execute permission, the command runs the installer automatically. If the installer reports a custom hook conflict, preserve the custom setup and report the conflict.

  ```sh
  hooks=$(git rev-parse --path-format=absolute --git-path hooks) &&
    { [ -x "$hooks/pre-commit" ] && [ -x "$hooks/commit-msg" ] && [ -x "$hooks/pre-push" ] || scripts/install-git-hooks.sh; }
  ```

- Run `scripts/install-git-hooks.sh` again after changing the hook scripts. The `pre-commit` hook blocks direct commits on `main`, and the `commit-msg` hook blocks AI attribution trailers and author/committer overrides. Before a push to `origin`, the push hook fetches with `--prune`, tries to fast-forward local `main`, and removes stale local branches that are already merged into `origin/main` (unoccupied, not being pushed, and with no live `origin` branch). A busy, dirty, or diverged checkout skips the `main` sync while still pruning stale branches and letting the feature push proceed.
- Always do your work in your own git worktree on a dedicated work branch. Multiple agents may work in this repository on the same machine at the same time, and separate worktrees keep their changes from conflicting.
- `main` is protected and requires a pull request and passing required CI checks (including for simple changes). Do not push directly to `origin/main` or merge locally into `main` and push `main`.
- Push your work branch to `origin`, open a pull request targeting `main`, and once `static-checks` (~1.5 min) passes on the PR, add it to the merge queue with `gh pr merge` (or the **Merge when ready** button). Open PRs run only `static-checks` (skipping heavy jobs so required checks resolve immediately); full CI runs once inside `merge_group` on your change combined with `main` and any PRs ahead of it, then merges it. You do not need to rebase onto `main` unless there is a conflict.
- **Size PRs with CI cost in mind and avoid serialized PR chains:** A `pull_request` run in `batch_submit_queue.yml` runs only `static-checks` (**~1.5 minutes**); the full code CI suite runs once in `merge_group` and takes **~11–13 minutes** (parallel builds, E2E, 3-shard Baseline Profile, and benchmark smoke checks; **~13–15 minutes** total wall-clock from PR open to merge). After merge, `main_release.yml` reuses verified `merge_group` artifacts and publishes a new APK in **~5.5–6.5 minutes** (~17–19 minutes from queueing PRs to a downloadable APK; add ~2–3 minutes when `official_release == version`, or ~16–17 minutes when no reusable `merge_group` run is found).
  - Do not split cohesive or overlapping work into multiple sequential/stacked PRs unless there is a strong reason (independent rollout, separate risk, or user request). Prefer landing closely related changes — especially ones touching the same hot files that would otherwise conflict and force rebases — in a single PR with clean commits (including when parallel swarm workers implement separate slices: integrate them onto one PR branch rather than opening a chain of conflicting PRs).
  - When multiple PRs are truly independent and non-conflicting, open them in parallel and add them to the merge queue together (`main`'s merge queue builds and merges up to 5 entries concurrently in one ~11.5–12.5-minute wave) rather than waiting for one to merge and rebasing the next.
  - If a PR must wait on another PR because of conflicts or dependencies, do not add it to the merge queue ahead of time just to burn a ~11–13-minute `merge_group` CI run across ~30 runners that will immediately be invalidated when the earlier PR lands or conflicts — combine them or queue after the base PR merges.
- After queueing a pull request, poll its queue state via GraphQL (`gh pr view --json` does not expose `isInMergeQueue`) until `state` is `MERGED`:

  ```sh
  gh api graphql -F n=<pr-number> \
    -f query='query($n:Int!){repository(owner:"AppEvol",name:"agents-term"){pullRequest(number:$n){state isInMergeQueue mergeStateStatus mergeQueueEntry{state position}}}}' \
    --jq '.data.repository.pullRequest'
  ```

  If `state` is still `OPEN` and `isInMergeQueue` drops to `false`, check the `merge_group` workflow run and PR timeline: if the queue run failed or hit a conflict, fix it and queue it again; if the `merge_group` run passed with no failure (GitHub's merge queue can silently drop a green entry without a `removed_from_merge_queue` event), re-queue it with `gh pr merge <pr-number>`.
- Do not use `gh event listen` to wait for a run or a merge, even when `gh` suggests it: event subscriptions are a preview feature that is off for this account, so it fails with HTTP 403. Use `gh run watch -i 30 <run-id>` for a known workflow run, and the query above or `gh pr view` to confirm the merge.
- Always pass `-i 30` (or longer) to `gh run watch`. Its default 3-second interval, across several sessions watching long CI runs at once, uses up the REST API quota (5,000 requests an hour, shared by every session on this account), and then `gh run watch`, `gh run view` and `gh pr create` fail with HTTP 403 until the hour resets. GraphQL has a separate quota, so `gh api graphql` queries like the one above still work while REST is exhausted; check both with `gh api rate_limit`.
- When polling full merge queue runs via GraphQL or waiting on long-running agent tabs, poll at **3–5 minute intervals (180–300s)** rather than tight loops (or use `gh run watch -i 30` or longer for a known run ID): full `merge_group` runs take ~11–13 minutes (and `main_release.yml` APK publishes take ~5.5–6.5 minutes with `merge_group` reuse), so 3–5 minute intervals avoid burning API quota, turns, and context while still catching failures and merges promptly (`pull_request` `static-checks` and doc-only fast-path `merge_group` runs finish in ~1.5–2 minutes and can use shorter intervals).
- After the pull request is merged into `main` and the work is finished, clean up your local worktree and delete the merged local branch (e.g., `git worktree remove <worktree-path>` and `git branch -d <branch>`) so stale worktrees do not pile up.

## Testing & CI

- **Read `docs/testing.md` to understand our full testing landscape and philosophy.** It documents our core testing philosophy (prefer tests that catch real bugs; avoid brittle change-detector / guard-changing tests), every test layer across the Android app and Rust VM daemon (unit/UI, wire contracts, Markdown and chrome visual goldens, stateful property-based tests, TLA+ formal verification & trace validation, `cargo-fuzz` + corpus replay, crash-consistency fault injection, resource-leak soak tests, multi-distro Docker VM E2E, Android Emulator E2E, micro/macrobenchmarks), local commands, Allure 3 reporting, and CI gating.
- Every test written in this repository must run in CI (`.github/workflows/batch_submit_queue.yml` and `.github/workflows/main_release.yml`) and hard-block PR merges into `main` (wire any new CI test job into the `ci-gate` / `All Required CI Checks` job). If a test is not valuable or reliable enough to run in CI and block PR merges, do not add or keep it.
- Avoid running the full Android instrumented E2E suite (`android-e2e`, `python3 -m infra android-e2e`, or `:app:connectedDebugAndroidTest`) locally and rely on CI instead. Multiple agents share the same VM space, Android emulator, ADB server, and forwarded ports (`2222`/`7591`), so `python3 -m infra android-retries android-e2e` serializes runs VM-wide across worktrees. Reserve local instrumented runs for narrowly targeted single-test debugging when needed.
- Only `.github/workflows/warm-caches.yml` (jobs in `_warm-caches.yml`) writes shared CI caches; every other workflow restores them read-only. See "CI Caches" in `docs/testing.md` before adding or changing a cache.
- Put CI setup steps shared by several jobs in the composite actions under `.github/actions/`, and see `docs/testing.md` ("CI Timing Analysis") for investigating CI bottlenecks via `ci-timing` / `python3 -m infra ci-timing`.
- A pull request that only changes documentation (`docs/` and top-level `*.md`, except `docs/live-debugging.md`, `docs/agents_debugging_tips.md`, and `docs/reminders.md`, which are embedded in the daemon binary) skips the Android build, unit test and emulator jobs and finishes in ~1.5–2 minutes. Keep documentation changes in their own pull request to get the fast path.

## Static Checks

- Run `scripts/static-checks.sh` before pushing (`--fix` applies automatic fixes); CI runs the same script and blocks merges on it. Also run `gradle lintAllDebug` when changing Android code. See `docs/testing.md` ("Static Checks & Android Lint") for the full tool list.
- Fix findings instead of silencing them. Both detekt and Android Lint baselines have been burned down to zero and removed — do not reintroduce a detekt `baseline.xml` or an Android `lint-baseline.xml`. Suppress a single finding inline (`# noqa: RULE`, `@Suppress("Rule")`, `# shellcheck disable=SCxxxx`, `tools:ignore="..."`) only with a reason in a comment.

## Markdown Rendering (`android/core/markdown/`, `android/ui/markdown/`)

- Chat Markdown is parsed by commonmark-java (`MarkdownParser` in `:core-markdown`) into an immutable block tree, then drawn by the composables in `:ui-markdown`. Change syntax handling in the parser, not with string matching in the UI.
- When a rendering change is intended, re-record Markdown visual goldens **on Linux** (`gradle :ui-markdown:testDebugUnitTest --tests '*MarkdownGoldenTest*' -Pgoldens=record`), inspect every changed PNG, and commit them with the change. See `docs/testing.md` ("Markdown Visual Golden Tests") for failure diffs (`*_compare.png`) and adding samples.
- `ChromeGoldenTest` holds the same kind of goldens for the theme-dependent app chrome (drawer, bars, composer, connect screen, themed controls, dialogs) in every theme. A theme refactor must leave them unchanged; when a change to the chrome's look is intended, re-record them with `--tests '*ChromeGoldenTest*' -Pgoldens=record` (see "Chrome Visual Golden Tests" in `docs/testing.md`).

## Debugging the Live App

- When debugging behavior on the phone, inspect the running app with `agents_term_app_cli` (installed alongside the Rust daemon at `~/.agents-term/bin/agents_term_app_cli`, or run `agentsterm-daemon app`; see `agents_term_app_cli --help` and `docs/live-debugging.md`) before guessing: `status`, `ping`, `ui --brief`, `state`, `logs`, `logcat`, `crash`, `dump`, and `screenshot -o <png>`.
- Run `agents_term_app_cli status` first. Exit code 3 means the app is not connected or the user has not enabled **Settings > Debug sharing > Allow VM agents to inspect the app**; ask the user to do that rather than retrying.
- **Prefer the DOM-like UI tree over screenshots:** `ui --brief` (alias `--tree`) returns a compact indented tree with screen/modal/drawer/IME header metadata, active-modal filtering, scroll ranges, and stable `@<id>` handles (`--within`, `--max-depth`, `--interactive`, `--all-windows`). Reserve `screenshot` for visual/layout checks — screenshots need the app in the foreground and pop a visible toast on the user's phone.
- **Driving the app:** `tap`, `long-press`, `type`, `scroll`, `swipe`, `key` (supports `back`, `enter`, named keys, and chords like `ctrl+c` / `shift+tab` for PTY tabs), and `wait` target elements by `--id @N`, `--tag`, `--text`, or `--within`. Pair actions with `--ui-diff --brief` (or `--ui --brief`) to verify changes in one RPC instead of taking post-action screenshots. Check `ime=visible(...)` before pressing `key back` to hide the keyboard so you don't dismiss a modal sheet unexpectedly. These need a second switch, **Allow VM agents to control the app** (`status` reports `controlReady`; exit code 3 with `control_disabled` means it is off — ask the user rather than retrying). Only drive the app when the task calls for it: the user is holding that phone, so clean up any temporary tabs/overlays and return to their starting tab when done.

## VM Daemon (`daemon/`)

- The VM daemon is a single static Rust binary in `daemon/` (built for `x86_64` and `aarch64` Linux musl). From the repository root, run `cargo test --manifest-path daemon/Cargo.toml` for the daemon and `python3 -m unittest discover -s daemon/installer` for its POSIX installer.
- **APK ↔ daemon release sync:** Every official CI release on `main` (`v<major>.<minor>.<run>-<sha>`, with `<major>.<minor>` read from `version` in the root `VERSION` file) pins `BuildConfig.DAEMON_RELEASE_BASE_URL` to its own GitHub Release tag so each released APK bootstraps the exact daemon binary built from the same commit. Unreleased local/PR/branch APK builds default to `releases/latest/download` and are shared via read-only GitHub Actions workflow artifacts (override with `-PdaemonReleaseBaseUrl=...` or `AGENTSTERM_DAEMON_RELEASE_BASE_URL` when testing unmerged daemon changes).
- **Official release builds:** `official_release` in the root `VERSION` file names the `<major>.<minor>` series that gets the official non-debug, profileable release APK. While it equals `version`, each release on `main` also carries `AgentsTerm-release.apk` and moves the rolling `official` release. The debug app has the application ID suffix `.debug` and installs next to the official app. See "Official Release Builds" in `docs/development.md`.
- All VM daemon binaries, config, logs, debug dumps, and split per-tab state live under `$HOME/.agents-term/` (overridable via `AGENTSTERM_HOME`; see `docs/architecture.md`). Treat `$HOME/.agents-term/` as read-only from agent tabs — only `agentsterm-daemon` writes to it.
- Agent sessions started from the app are child processes of the running daemon. Never restart the daemon or `agentsterm-daemon.service`, and never run `agentsterm-daemon install` or `daemon/installer/install.sh` against your real `HOME` from inside such a session. Doing so ends your session. Test on a scratch port with a temporary `AGENTSTERM_HOME` instead (`AGENTSTERM_HOME=$(mktemp -d) cargo run --manifest-path daemon/Cargo.toml -- serve --host 127.0.0.1 --port 7599`).
- To see where the daemon spends time, record a Perfetto trace of the running daemon with `agentsterm-daemon trace start` and `agentsterm-daemon trace stop` (or start a scratch daemon with `serve --trace-dir <dir>`) and open the file at <https://ui.perfetto.dev>. CI uploads traces of the daemons its E2E tests start as `daemon-traces-*` artifacts, and the latest `main` run's traces open in the Perfetto UI with one click from <https://appevol.github.io/agents-term/traces/>. Add probes with `trace::span`, `trace::async_span` and `trace::counter` (`daemon/src/sys/trace.rs`), and never put user content in a probe name or argument. See "Tracing the VM Daemon" in `docs/development.md`.
- **No cross-version compatibility needed:** the app and the daemon always run matching versions, because each APK pins the daemon release built from the same commit and the daemon self-updates to it. So a change to the REST/WebSocket contract or the app ↔ daemon command channel can change both sides together. It does not need to keep working with older app builds or older daemons, and there is no need for fallbacks or optional fields kept only for old versions. The one exception is `ServerInfo` and `DaemonUpdateStatus`, which the app reads from the previous daemon in order to update it.
- **Wire models are generated:** the Rust types in `daemon/src/protocol/` define the app ↔ daemon JSON. The app's Kotlin models (`android/core/data/.../data/WireModels.kt`) and the fixtures in `contracts/wire-v1/` are generated from them, so never edit those by hand. After changing a wire type, run `UPDATE_CONTRACT_FIXTURES=1 cargo test --manifest-path daemon/Cargo.toml protocol::` and commit the result; a daemon test fails in CI when they are out of date. See "Wire Contract" in `docs/testing.md`.

## Agent Productivity Bugs (`#agent-productivity`)

- While executing tasks, if you hit surprises, friction, or gotchas that trip up or slow down execution, file a bug in this repository with the `agent-productivity` label (e.g., `gh issue create --label bug --label agent-productivity ...`) and note the `#agent-productivity` category.
- Check existing issues first (`gh issue list --label agent-productivity` or `gh issue list --search "..."`) to avoid filing duplicates.
- If a matching issue already exists, do not open a new one—react to it instead to signal-boost it (e.g., `gh api repos/AppEvol/agents-term/issues/<number>/reactions -f content=+1`).

## Feature Change Logs (`docs/features_logs/`)

- Record notable feature changes (added, modified, removed) in `docs/features_logs/` so future retrospectives can easily track how the product evolved.
- Put each feature change in its own new Markdown file under the week's directory, named with the Monday of that week (`YYYY-MM-DD`) and a dated kebab-case slug: `docs/features_logs/<monday-YYYY-MM-DD>/<YYYY-MM-DD>-<short-slug>.md` (e.g., `docs/features_logs/2026-12-14/2026-12-18-cyberpunk-theme.md`).
- Do **not** append to a shared weekly `.md` file (such as legacy `docs/features_logs/2026-11-23.md`). Separate per-PR fragment files prevent parallel pull requests in the same week from colliding in the merge queue.
- Keep each fragment brief and organized as concise bullet points so entries stay scannable (see `docs/features_logs/README.md` for the template).
- Include a link to the pull request or issue (e.g., `[PR #123](https://github.com/AppEvol/agents-term/pull/123)` or `[#97](https://github.com/AppEvol/agents-term/issues/97)`).

