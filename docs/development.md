# Development, Testing & Releases

Guide for building, testing, and releasing the AgentsTerm Android client (Kotlin + Jetpack Compose + Material 3) and VM daemon (`daemon-rs/`).

## Prerequisites

On a Debian/Ubuntu VM, install all required toolchains in one step:

```bash
sudo ./install_deps.sh       # install missing dependencies (safe to re-run)
./install_deps.sh --check    # verify toolchains without modifying anything
```

The script reuses an Android SDK that is already installed: `ANDROID_HOME` (or `ANDROID_SDK_ROOT`), then the one an earlier run recorded in `/etc/profile.d/agentsterm-dev.sh`, then `~/Android/Sdk`. Otherwise it installs one in `/opt/android-sdk`.

It also sets up the Android emulator when the machine can run it (x86_64 with KVM): the emulator, the system image CI tests on (`system-images;android-35;google_apis;x86_64`, about 4 GB on disk) and a virtual device named `agentsterm-api35`. This part is optional; `--check` reports it but does not fail without it. See [Running the Emulator](#running-the-emulator).

Manual requirements:

- **JDK 17 or newer** to run Gradle 9.3.1 (the Java compilation target is configured in `app/build.gradle.kts`).
- **JDK 21** to run the unit tests: Robolectric needs Java 21 for its Android SDK 36 sandbox. It does not have to be the default JDK. `app/build.gradle.kts` requests a Java 21 toolchain for the test tasks, so Gradle uses an installed JDK 21 (for example `openjdk-21-jdk-headless` in `/usr/lib/jvm`) and otherwise downloads one into `~/.gradle/jdks` on the first test run.
- **Android SDK** with `ANDROID_SDK_ROOT` (or `ANDROID_HOME`) exported:
  - `platforms;android-36.1` (SDK 36, minor API level 1 / Android 16)
  - `build-tools;36.0.0` (or latest 36.x)
  - `platform-tools` (for `adb`)
- **Gradle 9.3.1+** on `PATH` (this repository pins `9.3.1` in `gradle/wrapper/gradle-wrapper.properties` without committing `gradlew` or `gradle-wrapper.jar`).
- **Rust toolchain** (`rustup`, `cargo`, `rustfmt`, `clippy`, and musl targets `x86_64-unknown-linux-musl` and `aarch64-unknown-linux-musl`) for building and testing `daemon-rs/`.

> **Important:** Do **not** commit `local.properties` or any `*.keystore` files. Set `ANDROID_SDK_ROOT` or `ANDROID_HOME` via the environment instead.

## Running the Emulator

With the emulator set up by `install_deps.sh`, start the virtual device without a window, using the same options as CI, and wait until it has booted:

```bash
export PATH="$PATH:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator"
emulator -avd agentsterm-api35 -no-snapshot-save -no-window -gpu swiftshader_indirect \
  -noaudio -no-boot-anim -camera-back none >/tmp/emulator.log 2>&1 &
adb wait-for-device shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done'
```

- Install a debug build with `adb install -r app/build/outputs/apk/debug/*.apk`, and look at the screen with `adb exec-out screencap -p > /tmp/screen.png`.
- Inside the emulator, the VM's own `127.0.0.1` is `10.0.2.2`; alternatively `adb reverse tcp:7599 tcp:7599` makes a daemon on that port reachable as `127.0.0.1:7599`.
- Stop it with `adb emu kill`. Only one agent at a time can use the virtual device: check `adb devices` before starting it.
- With software graphics (`-gpu swiftshader_indirect`), the whole emulator can freeze when pixels are read back (`adb exec-out screencap`, `UiAutomation.takeScreenshot()`, `PixelCopy`, `agents_term_app_cli screenshot`, `agentsterm-daemon artifact preview`) while a WebView is drawing a very heavy page, such as a full-screen 60 fps canvas combined with CSS 3D transforms. `adb` then loses the device, and the app's data is gone after the restart. This is the emulator, not the code under test: try such pages on a phone, or take the screenshot while a simpler page is showing.

## Debug Signing Keystore

`app/build.gradle.kts` signs debug builds using the first available keystore:

1. `${rootDir}/debug.keystore` (used by CI when decoding `DEBUG_KEYSTORE_BASE64`, or if you place a keystore in your checkout).
2. The main checkout's `debug.keystore` when building from a linked `git worktree`.
3. AGP's default debug signing config (`~/.android/debug.keystore`, generated automatically if missing).

Fresh clones and git worktrees therefore build out of the box with no manual keystore setup.

## Static Checks

Linting, formatting, import order, and dead-code detection for Kotlin, Python, shell scripts, and GitHub workflows run from one script (CI runs the same one). It needs a JDK on `PATH` plus `uv` or `python3 -m venv`, and downloads its pinned tools into `~/.cache/agentsterm-static-checks` on first use:

```bash
scripts/static-checks.sh          # check
scripts/static-checks.sh --fix    # apply automatic fixes, then check
gradle :app:lintDebug             # Android Lint (needs the Android SDK)
```

## Running Tests

### Android Unit & Golden Tests

```bash
# Run all Android unit tests (including Markdown golden tests via Robolectric)
gradle :app:testDebugUnitTest

# Run protocol models, pairing URI parser, WebSocket state reducer, and SSH bootstrap tests
gradle :app:testDebugUnitTest --tests "com.appevol.agentsterm.ModelsAndStateTest"

# Re-record Markdown golden images on Linux after an intentional rendering change
gradle :app:testDebugUnitTest --tests '*MarkdownGoldenTest*' -Pgoldens=record
```

### VM Daemon & Installer Tests

```bash
cargo test --manifest-path daemon-rs/Cargo.toml
python3 -m unittest discover -s daemon-rs/tests
```

### Multi-Distro Docker VM & Android Emulator E2E Tests

See [`e2e/docker-vm/README.md`](../e2e/docker-vm/README.md) for running headless multi-distro VM daemon E2E suites and Android Emulator ↔ Docker VM instrumented tests.

## Tracing the VM Daemon (Perfetto)

The daemon can record a [Perfetto](https://perfetto.dev) trace of itself. Tracing is off until a recording starts. There are two ways to start one:

```bash
# A daemon that is already running:
agentsterm-daemon trace start            # prints the path of the trace file
agentsterm-daemon trace stop             # prints it again once the file is complete

# From the first moment of a new daemon:
agentsterm-daemon serve --trace-dir /path/to/traces
```

Open the file at <https://ui.perfetto.dev>.

- `trace start` saves into `~/.agents-term/traces/` unless `--dir <folder>` names another folder. Reproduce the slow behavior, then run `trace stop`.
- `serve --trace-dir` records until the daemon exits. A daemon that restarts in place for a self-update keeps the flag and starts a new file in the same folder.
- Each recording gets its own file, `agentsterm-daemon-<UTC time>-<pid>.pftrace`. The daemon appends to it about once a second, so a daemon that crashes or is killed leaves a trace that lacks at most its last second.
- Only one recording runs at a time. `trace start` fails while one is running and names its file.

What a trace shows:

| Track | Contents |
| --- | --- |
| `http` | One slice per request, named after the route template (`GET /api/tabs/{id}/messages`), with the response status. The slice ends when the response headers are ready. |
| `turn` | One slice per agent or shell turn, from process start to the end of the turn. |
| Threads | `ws.broadcast`, `turn.output_chunk`, `turn.emit_delta`, `store.save`, `store.write_file`, `pty.output`, `pty.input`, with byte counts. |
| Counters | `memory.rss_bytes`, `ws.clients`, `turns.active`, `tabs.open`, sampled every 250 ms. |

Limits:

- A turn or request that began before the recording started is not in the trace. One still running when it stops is shown as unfinished.
- The daemon holds at most 250,000 events between two writes and stops adding to a file at 256 MB. `trace stop` warns when events were left out.
- A trace holds names, durations and sizes only. It has no message text, prompts, paths or tokens, so it is safe to attach to an issue.

Timestamps use `CLOCK_BOOTTIME`, Perfetto's default clock, so a system trace recorded on the same VM at the same time (for example with Perfetto's `tracebox`) lines up with the daemon trace when both are opened together.

To trace more code, add a probe from `daemon-rs/src/trace.rs`: `trace::span("name")` for work that stays on one thread with no `.await` inside, `trace::async_span("category", "name")` for work that crosses `.await` points, and `trace::counter("name", value)` for a number. A probe costs one atomic load while no trace is being recorded. Never put user content in a name or an argument.

### Traces of the Daemon E2E Tests

Every CI run records the daemons its tests start and uploads the traces as artifacts, kept for 7 days, also when the job fails:

| Artifact | Daemons | How they are traced |
| --- | --- | --- |
| `daemon-traces-rust-tests` | The Rust integration tests (`daemon-rs/tests/`) | The test helpers pass `serve --trace-dir`. Each test has its own folder, named after the test. |
| `daemon-traces-docker-vm-<target>` | The Linux VM E2E suite, one artifact per distro | The VM asks its daemon to `trace start` every two seconds, because these tests install and restart the daemon the way a user's VM does. A restarted daemon is recording again within two seconds. |
| `daemon-traces-android-e2e` | The real-VM daemon of the Android E2E tests | Same as the Linux VM suite. |

**One-click viewing.** The traces of the latest `main` run (both Android app and VM daemon suites) are published at <https://appevol.github.io/agents-term/traces/>. Each trace there has an **Open** link that loads it straight into the Perfetto UI, with no download and no sign-in. The page is rebuilt by every `main` run. A suite that the run did not record (the Rust and Linux VM suites are skipped when the daemon did not change) keeps the traces of the last run that recorded it, and the page says which run each suite came from. Traces of pull request runs are only available as the artifacts above: GitHub serves artifacts zipped and behind a sign-in, which the Perfetto UI cannot fetch.

To get the same traces locally, set `AGENTSTERM_TEST_TRACE_DIR=<folder>` for `cargo test`, set `E2E_TRACE_DIR=<folder>` for the Linux VM suite. A container you start yourself with `e2e/docker-vm/start_vm.sh --trace-dir <folder>` keeps its traces inside until you run `e2e/docker-vm/collect_traces.sh <container> <folder>`.

## Tracing the Android App (Perfetto)

The Android app is `<profileable android:shell="true">` and emits custom Perfetto / Systrace sections via `appTrace(...)` (`core-markdown/src/main/java/com/appevol/agentsterm/trace/AppTrace.kt`), plus Jetpack Compose composable tracing (`androidx.compose.runtime:runtime-tracing` + `androidx.tracing:tracing-perfetto-binary`) and `ReportDrawnWhen` for time-to-full-display.

Instrumented hot paths (static names only, no user content):

- **Markdown parsing:** `MarkdownParser.parseDocument`, `StreamingMarkdown.update`, `StreamingMarkdown.openFenceFastPath`, `AsyncMarkdown.bgParse`, `ChatMarkdownCache.prepareFrame`
- **Chat feed & Markdown layout/rendering:** `ChatFeed.buildItems`, `MarkdownInline.build`, `Markdown.inlineCodeChips`, `MarkdownTable.measure`
- **WebSocket & state:** `Ws.decodeEnvelope`, `Ws.applyEnvelope`, `Ws.reduceEvent`, `Ws.flushDeltas`, `Workspace.toChromeState`
- **Terminal:** `TerminalCanvas.draw`, `Terminal.decodeFrame`, `Terminal.linkDetect`, `Terminal.plainText`

Every CI run also captures Android Perfetto traces as 7-day artifacts and publishes representative traces at <https://appevol.github.io/agents-term/traces/>:

| Artifact | Source | Notes |
| --- | --- | --- |
| `app-traces-android-e2e` | `:app:connectedDebugAndroidTest` | Recorded via `adb shell perfetto` (24 MB ring buffer) around the E2E suite (`scripts/ci/run_android_e2e.py`). |
| `app-traces-macrobenchmark` | `:macrobenchmark:connectedBenchmarkAndroidTest` | Full Perfetto + Compose composable tracing (`androidx.benchmark.fullTracing.enable=true`) and `TraceSectionMetric` measurements. Pages publishes the final iteration per benchmark (gzipped). |
| `app-traces-microbenchmark` | `:microbenchmark:connectedReleaseAndroidTest` | `MicrobenchmarkConfig(traceAppTagEnabled = true)` captures `core-markdown` trace sections. |

### Real-Device JankStats & Baseline Profiles

- **JankStats (`androidx.metrics:metrics-performance`)**: `MainActivity` tracks UI frame jank tagged with the active screen (`connect`, `settings`, `workspace:chat`, `workspace:terminal`, `workspace:empty`). Aggregated counters, per-screen breakdown, and recent jank samples are surfaced via `agents_term_app_cli state` (`ui.jankStats`), severe jank frames (>= 50 ms, rate-limited) are logged to `DebugRecorder`, and debug dumps record a `jank_summary` event.
- **Baseline Profiles (`androidx.profileinstaller:profileinstaller`)**: `app/src/main/baseline-prof.txt` ships a checked-in ART Baseline Profile compiled into `assets/dexopt/baseline.prof`. `BaselineProfileGenerator` in `:macrobenchmark` runs in CI and exports fresh `*-baseline-prof.txt` profiles into the `macrobenchmark-results/baseline-profile/` artifact for refreshing it. Both `StartupMacrobenchmark` and `ChatScrollMacrobenchmark` measure `CompilationMode.None()` alongside `CompilationMode.Partial(BaselineProfileMode.Require)` to verify the packaged Baseline Profile in CI.

## CI Pipeline Layout and Timing

- Setup shared by several jobs lives in composite actions under `.github/actions/`: `setup-python` (the one Python pin), `setup-android` (JDK 21, Android SDK, Gradle, and optional keystore, Robolectric and libghostty-vt caches), `cache-cargo` and `run-android-emulator` (KVM plus the CI emulator profile). Change versions and cache keys there, not in each job.
- The last job of every run, `CI Timing Report`, writes a Gantt chart of the jobs, the likely critical path, and the slowest and most repeated steps to the run summary. It uploads every job and step with timestamps, queue time and durations as the `ci-timing` artifact (`timing.json`, kept 90 days). It is not part of `ci-gate` and never blocks a merge.
- To see where a run spent its time:

  ```sh
  gh run download <run-id> -n ci-timing -D /tmp/ci-timing   # runs that had the job
  python3 scripts/ci/ci_timing_report.py --run-id <run-id> --output-dir /tmp/ci-timing   # any run, computed now
  ```

## Building & Installing the Android APK

### Debug APK

```bash
gradle :app:assembleDebug
```

The compiled debug APK is written to:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Install onto a connected Android device:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

> **Testing unmerged daemon changes:** Unreleased local/PR APK builds default `BuildConfig.DAEMON_RELEASE_BASE_URL` to `releases/latest/download`. Override it with `-PdaemonReleaseBaseUrl=...` or `AGENTSTERM_DAEMON_RELEASE_BASE_URL` when testing an unmerged daemon binary.

### Signed Release APK / AAB (Optional)

Release builds read signing credentials from environment variables (`app/build.gradle.kts`):

```bash
export KEYSTORE_PATH="/path/to/my-upload-key.jks"
export STORE_PASSWORD="<store-password>"
export KEY_PASSWORD="<key-password>"

gradle :app:assembleRelease   # -> app/build/outputs/apk/release/app-release.apk
gradle :app:bundleRelease     # -> app/build/outputs/bundle/release/app-release.aab
```

## Automatic Verified Releases (GitHub Actions)

Every push to `main` that passes `Static Checks`, `Build APK & Unit Tests`, the VM daemon tests, and `End-to-End Android Instrumented Tests` automatically publishes a new versioned GitHub Release (`v<major>.<minor>.<run_number>-<short_sha>`, where `<major>.<minor>` is read from the root `VERSION` file) with auto-generated release notes, incrementing Android `versionCode` / `versionName`, and both `AgentsTerm-debug.apk` and `AgentsTerm-v<major>.<minor>.<run_number>-<short_sha>-debug.apk` attached alongside the `x86_64` and `aarch64` daemon binaries, SHA-256 checksums, and Ed25519 `.sha256.sig` signatures. Bump `version` in the `VERSION` file to advance the release minor/major series across Android, CI, and the Rust daemon.

### Official Release Builds (`official_release`)

The `VERSION` file has two settings:

```text
version=0.4
official_release=0.4
```

- `version` is the `<major>.<minor>` series that `main` builds.
- `official_release` is the series that gets the official release APK: the `release` build type, which is not debuggable, is profileable, and is signed with the release keystore. It may be behind `version` but not ahead of it (`scripts/ci/is_official_release_build.sh` fails otherwise).

While the two are equal, every green `main` build also attaches `AgentsTerm-release.apk` and `AgentsTerm-v<major>.<minor>.<run_number>-<short_sha>-release.apk` to its versioned release, and moves the rolling `official` release to that build. After `version` moves on (say to `0.5`) and `official_release` stays at `0.4`, `main` publishes debug APKs only and the last `0.4` build remains the official one. Set `official_release=0.5` to promote the new series. The release cleanup job keeps the newest official build of every series.

- **Newest official APK:** `https://github.com/AppEvol/agents-term/releases/download/official/AgentsTerm-release.apk`
- The debug app has the application ID suffix `.debug`, so it installs next to the official app. The two are signed with different keys and do not share data.
- The official app only offers updates to official builds. It reads the tag of the newest one from `official-release-tag.txt` on the `official` release. The debug app keeps following GitHub's Latest release.
- Official release builds (and `benchmark` builds, which inherit from `release`) run with R8 minification and resource shrinking enabled (`app/proguard-rules.pro`, [#291](https://github.com/AppEvol/agents-term/issues/291)).

The `build-release-apk` job runs on `main` only, in the `release-signing` GitHub Environment, and needs these environment secrets when the series is official:

| Secret | Value |
| --- | --- |
| `RELEASE_KEYSTORE_BASE64` | The release keystore, base64-encoded. The key alias must be `upload`. |
| `STORE_PASSWORD` | The keystore password. |
| `KEY_PASSWORD` | The key password. |

To create the keystore and store it:

```bash
keytool -genkeypair -v -keystore agentsterm-release.jks -alias upload -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 agentsterm-release.jks | gh secret set RELEASE_KEYSTORE_BASE64 --env release-signing
gh secret set STORE_PASSWORD --env release-signing
gh secret set KEY_PASSWORD --env release-signing
```

Keep a backup of the keystore and its passwords outside GitHub. Android only installs an update signed with the same key, so losing the key means every user has to uninstall and reinstall the official app.

### Release Signing Key (`release-signing` Environment)

The `publish-apk` job runs in the `main`-only GitHub Environment `release-signing` and reads the Ed25519 PKCS#8 PEM private key from the `DAEMON_RELEASE_SIGNING_KEY` environment secret. `scripts/ci/publish_versioned_releases.sh` verifies that the private key derives the exact public key committed in `daemon-rs/src/release_signing.pub` (and mirrored in `daemon-rs/install.sh`) before signing and uploading `.sha256.sig` assets.

To generate or rotate the signing keypair:

```bash
python3 scripts/release_signing.py keygen --out /tmp/agentsterm-release-signing.pem --pub-out daemon-rs/src/release_signing.pub
# Store /tmp/agentsterm-release-signing.pem in the main-only `release-signing` GitHub Environment secret `DAEMON_RELEASE_SIGNING_KEY`,
# update DEFAULT_RELEASE_SIGNING_PUBKEY in daemon-rs/install.sh to match, then securely delete /tmp/agentsterm-release-signing.pem.
```

Each official release pins `BuildConfig.DAEMON_RELEASE_BASE_URL` to its own GitHub Release tag so every released APK bootstraps the exact daemon binary built from the same commit.

- **Always-latest verified APK:** `https://github.com/AppEvol/agents-term/releases/latest/download/AgentsTerm-debug.apk`
- **Legacy rolling tag link (also kept in sync):** `https://github.com/AppEvol/agents-term/releases/download/latest/AgentsTerm-debug.apk`
