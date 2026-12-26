# Development & Releases

Guide for setting up local toolchains, running the emulator, live tracing, building APKs, and publishing verified releases for the AgentsTerm Android client (Kotlin + Jetpack Compose + Material 3) and VM daemon (`daemon/`). For the full testing landscape, static checks, test commands, and CI gating, see the [Testing Guide](testing.md).

## Prerequisites

On a Debian/Ubuntu VM, install all required toolchains in one step:

```bash
sudo ./install_deps.sh                 # install missing dependencies (safe to re-run)
sudo ./install_deps.sh --with-docker   # opt in to docker.io + docker group (root-equivalent)
./install_deps.sh --check              # verify toolchains without modifying anything
```

The script installs and manages both Rust (`~/.cargo/bin`) and the Android SDK strictly as the invoking user (never executing `sdkmanager` as root) and writes user-scoped environment settings to `~/.config/agentsterm/dev-env.sh` sourced from `~/.profile` / `~/.bashrc` rather than pointing `/usr/local/bin` or `/etc/profile.d` at user-writable directories. It reuses an Android SDK that is already installed: `ANDROID_HOME` (or `ANDROID_SDK_ROOT`), then `~/.config/agentsterm/dev-env.sh`, then `~/Android/Sdk`, then an existing user-owned `/opt/android-sdk`; otherwise it installs into `~/Android/Sdk`. Docker is optional (only for `e2e/docker-vm` tests) and requires `--with-docker` because membership in the `docker` group grants root-equivalent access on the host.

It also sets up the Android emulator when the machine can run it (x86_64 with KVM): the emulator, the system image CI tests on (`system-images;android-35;google_apis;x86_64`, about 4 GB on disk) and a virtual device named `agentsterm-api35`. This part is optional; `--check` reports it but does not fail without it. See [Running the Emulator](#running-the-emulator).

Manual requirements:

- **JDK 17 or newer** to run Gradle 9.9.3 (the Java compilation target is configured in `android/app/build.gradle.kts`).
- **JDK 21** to run the unit tests: Robolectric needs Java 21 for its Android SDK 36 sandbox. It does not have to be the default JDK. `android/app/build.gradle.kts` requests a Java 21 toolchain for the test tasks, so Gradle uses an installed JDK 21 (for example `openjdk-21-jdk-headless` in `/usr/lib/jvm`) and otherwise downloads one into `~/.gradle/jdks` on the first test run.
- **Android SDK** with `ANDROID_SDK_ROOT` (or `ANDROID_HOME`) exported:
  - `platforms;android-37.1` (SDK 37, minor API level 1 / Android 17)
  - `build-tools;36.0.0` (or latest 36.x)
  - `platform-tools` (for `adb`)
- **Gradle 9.9.3+** on `PATH` (this repository pins `9.9.3` in `gradle/wrapper/gradle-wrapper.properties` without committing `gradlew` or `gradle-wrapper.jar`).
- **Rust toolchain** (`rustup`, `cargo`, `rustfmt`, `clippy`, and musl targets `x86_64-unknown-linux-musl` and `aarch64-unknown-linux-musl`) for building and testing `daemon/`.

> **Important:** Do **not** commit `local.properties` or any `*.keystore` files. Set `ANDROID_SDK_ROOT` or `ANDROID_HOME` via the environment instead.

## Running the Emulator

With the emulator set up by `install_deps.sh`, start the virtual device without a window, using the same options as CI, and wait until it has booted:

```bash
export PATH="$PATH:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator"
emulator -avd agentsterm-api35 -no-snapshot-save -no-window -gpu swiftshader_indirect \
  -noaudio -no-boot-anim -camera-back none >/tmp/emulator.log 2>&1 &
adb wait-for-device shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done'
```

- Install a debug build with `adb install -r android/app/build/outputs/apk/debug/*.apk`, and look at the screen with `adb exec-out screencap -p > /tmp/screen.png`.
- Inside the emulator, the VM's own `127.0.0.1` is `10.0.2.2`; alternatively `adb reverse tcp:7599 tcp:7599` makes a daemon on that port reachable as `127.0.0.1:7599`.
- Stop it with `adb emu kill`. Only one agent at a time can use the virtual device: check `adb devices` before starting it.
- With software graphics (`-gpu swiftshader_indirect`), the whole emulator can freeze when pixels are read back (`adb exec-out screencap`, `UiAutomation.takeScreenshot()`, `PixelCopy`, `agents_term_app_cli screenshot`, `agentsterm-daemon artifact preview`) while a WebView is drawing a very heavy page, such as a full-screen 60 fps canvas combined with CSS 3D transforms. `adb` then loses the device, and the app's data is gone after the restart. This is the emulator, not the code under test: try such pages on a phone, or take the screenshot while a simpler page is showing.

## Debug Signing Keystore

`android/app/build.gradle.kts` signs debug builds using the first available keystore:

1. `${rootDir}/debug.keystore` (used by CI on `main` pushes / `workflow_dispatch` when decoding `DEBUG_KEYSTORE_BASE64`, or if you place a keystore in your checkout; PR, merge-queue, and emulator test jobs generate a throwaway debug keystore instead).
2. The main checkout's `debug.keystore` when building from a linked `git worktree`.
3. AGP's default debug signing config (`~/.android/debug.keystore`, generated automatically if missing).

Fresh clones and git worktrees therefore build out of the box with no manual keystore setup.

## Testing & Static Checks

All testing philosophy, static checks, unit/UI/golden tests, property-based tests, TLA+ formal verification, daemon fuzzing, crash-consistency fault injection, soak tests, E2E suites, benchmarks, and CI gating are documented in the [Testing Guide](testing.md).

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

To trace more code, add a probe from `daemon/src/sys/trace.rs`: `trace::span("name")` for work that stays on one thread with no `.await` inside, `trace::async_span("category", "name")` for work that crosses `.await` points, and `trace::counter("name", value)` for a number. A probe costs one atomic load while no trace is being recorded. Never put user content in a name or an argument.

For CI-recorded daemon and Android Perfetto trace artifacts and one-click viewing at <https://appevol.github.io/agents-term/traces/>, see [Perfetto Traces from CI Tests](testing.md#perfetto-traces-from-ci-tests).

## Tracing the Android App (Perfetto)

The Android app is `<profileable android:shell="true">` and emits custom Perfetto / Systrace sections via `appTrace(...)` (`android/core/trace/src/main/java/com/appevol/agentsterm/trace/AppTrace.kt`), plus Jetpack Compose composable tracing (`androidx.compose.runtime:runtime-tracing`) and `ReportDrawnWhen` for time-to-full-display.

Instrumented hot paths (static names only, no user content):

- **Markdown parsing:** `MarkdownParser.parseDocument`, `StreamingMarkdown.update`, `StreamingMarkdown.openFenceFastPath`, `AsyncMarkdown.bgParse`, `ChatMarkdownCache.prepareFrame`
- **Chat feed & Markdown layout/rendering:** `ChatFeed.buildItems`, `MarkdownInline.build`, `Markdown.inlineCodeChips`, `MarkdownTable.measure`
- **WebSocket & state:** `Ws.decodeEnvelope`, `Ws.applyEnvelope`, `Ws.reduceEvent`, `Ws.flushDeltas`, `Workspace.toChromeState`
- **Terminal:** `TerminalCanvas.draw`, `Terminal.decodeFrame`, `Terminal.linkDetect`, `Terminal.plainText`

For CI-captured Android Perfetto trace artifacts (`app-traces-android-e2e`, `app-traces-macrobenchmark`, `app-traces-microbenchmark`) and CI pipeline timing analysis, see the [Testing Guide](testing.md).

### Real-Device JankStats & Baseline Profiles

- **JankStats (`androidx.metrics:metrics-performance`)**: `MainActivity` tracks UI frame jank tagged with the active screen (`connect`, `settings`, `workspace:chat`, `workspace:terminal`, `workspace:empty`). Aggregated counters, per-screen breakdown, and recent jank samples are surfaced via `agents_term_app_cli state` (`ui.jankStats`), severe jank frames (>= 50 ms, rate-limited) are logged to `DebugRecorder`, and debug dumps record a `jank_summary` event.
- **Baseline Profiles (`androidx.profileinstaller:profileinstaller`)**: Generated fresh at CI build time (no checked-in `baseline-prof.txt` in Git). In `_android-benchmarks.yml`, `baseline-profile-build`, `baseline-profile-generate` (3 balanced shards), and `baseline-profile-merge` run `BaselineProfileGenerator` against the unminified, non-debuggable `:app:benchmarkProfile` variant so ART records unobfuscated class/method signatures (filtering out benchmark-only harness classes) for both `baseline-prof.txt` and `startup-prof.txt`, validate and merge them, and upload the `baseline-profile` artifact (also cached on `main` for `macrobenchmark-build`, where `StartupMacrobenchmark`, `ChatScrollMacrobenchmark`, and `NewTabMacrobenchmark` verify `CompilationMode.Partial(BaselineProfileMode.Require)` against `CompilationMode.None()`). On `main`, `build-release-apk` consumes that exact-commit artifact (reused from `merge_group` when available) so every official Release APK ships an up-to-date `assets/dexopt/baseline.prof`. Local `:app:assembleRelease` builds still succeed using AndroidX library baseline profiles, or accept `-Pagentsterm.baselineProfileDir=<dir>` (or `AGENTSTERM_BASELINE_PROFILE_DIR`) to bundle a generated app profile.

## Building & Installing the Android APK

### Debug APK

```bash
gradle :app:assembleDebug
```

The compiled debug APK is written to:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

Install onto a connected Android device:

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

> **Testing unmerged daemon changes:** Unreleased local/PR APK builds default `BuildConfig.DAEMON_RELEASE_BASE_URL` to `releases/latest/download`. Override it with `-PdaemonReleaseBaseUrl=...` or `AGENTSTERM_DAEMON_RELEASE_BASE_URL` when testing an unmerged daemon binary.

### Signed Release APK / AAB (Optional)

Release builds read signing credentials from environment variables (`android/app/build.gradle.kts`):

```bash
export KEYSTORE_PATH="/path/to/my-upload-key.jks"
export STORE_PASSWORD="<store-password>"
export KEY_PASSWORD="<key-password>"

gradle :app:assembleRelease   # -> android/app/build/outputs/apk/release/app-release.apk
gradle :app:bundleRelease     # -> android/app/build/outputs/bundle/release/app-release.aab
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
- `official_release` is the series that gets the official release APK & Google Play AAB: the `release` build type, which is not debuggable, is profileable, uses Google Play as its update channel (no GitHub APK self-updater), and is signed with the release keystore. It may be behind `version` but not ahead of it (`python3 -m infra is-official-release` fails otherwise).

While the two are equal, every green `main` build also attaches `AgentsTerm-release.apk`, `AgentsTerm-v<major>.<minor>.<run_number>-<short_sha>-release.apk`, `AgentsTerm-release.aab`, `AgentsTerm-v<major>.<minor>.<run_number>-<short_sha>-release.aab`, their `.sha256` checksums, and the R8 `AgentsTerm-v<major>.<minor>.<run_number>-<short_sha>-mapping.txt` file to its versioned release (and uploads a 90-day `app-release-mapping` CI artifact so obfuscated crash traces remain retraceable), and moves the rolling `official` release to that build. After `version` moves on (say to `0.5`) and `official_release` stays at `0.4`, `main` publishes debug APKs only and the last `0.4` build remains the official one. Set `official_release=0.5` to promote the new series. The release cleanup job keeps the newest official build of every series.

- **Newest official APK / Play AAB:**
  - `https://github.com/AppEvol/agents-term/releases/download/official/AgentsTerm-release.apk`
  - `https://github.com/AppEvol/agents-term/releases/download/official/AgentsTerm-release.aab`
- The debug app has the application ID suffix `.debug`, so it installs next to the official app. The two are signed with different keys and do not share data.
- The official app is Play Store compliant: its **Settings → App Updates** card shows Google Play as its update channel and never polls GitHub Releases or prompts users to sideload APKs. The debug app keeps following GitHub's Latest release.
- Official release builds (and `benchmark` builds, which inherit from `release`) run with R8 minification and resource shrinking enabled (`android/app/proguard-rules.pro`, [#291](https://github.com/AppEvol/agents-term/issues/291)).
- `build-release-apk` verifies both the built APK and AAB with `python3 -m infra verify-release-apk` before upload: `apksigner` v2/v3 and `jarsigner` signature verification rejecting Android Debug certificates, `package=com.appevol.agentsterm`, `android:debuggable=false`, zero exported Compose/test activities, packaged Baseline Profile, all Android `libghostty_vt_jni.so` ABIs in the AAB, and non-empty R8 `mapping.txt`.

The `build-release-apk` job runs on `main` only, in the `release-signing` GitHub Environment, and reads these configured environment secrets when the series is official:

| Secret | Value |
| --- | --- |
| `RELEASE_KEYSTORE_BASE64` | The release keystore, base64-encoded. The key alias must be `upload`. |
| `STORE_PASSWORD` | The keystore password. |
| `KEY_PASSWORD` | The key password. |

To generate or rotate the upload keystore and store it:

```bash
keytool -genkeypair -v -keystore agentsterm-release.jks -alias upload -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 agentsterm-release.jks | gh secret set RELEASE_KEYSTORE_BASE64 --env release-signing
gh secret set STORE_PASSWORD --env release-signing
gh secret set KEY_PASSWORD --env release-signing
```

Keep a backup of the keystore and its passwords outside GitHub. Android only installs an update signed with the same key, so losing the key means every user has to uninstall and reinstall the official app.

### Google Play Internal Testing Auto-Upload (`release-signing` Environment)

After `publish-release` finishes uploading the official release and its pinned VM daemon binaries to GitHub Releases, the `publish-play-internal` job in `.github/workflows/_release.yml` automatically uploads `app-release.aab` to the Google Play **Internal testing** track via `python3 -m infra publish-play-internal` (`infra/release/play_upload.py`, zero-dependency Python stdlib + `openssl`).

- Runs only on `main` when `official_release == version` and this run is the newest official build.
- Uses `--status auto` (attempts `completed`, and automatically falls back to `draft` while the app is still in Play Console's initial draft state).
- Skips cleanly with exit code `0` until `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON` is configured in the `release-signing` GitHub Environment.

One-time setup to enable automatic uploads:

1. **Create the app and upload the first `.aab` manually once:** Google Play requires the initial App Bundle for a new package (`com.appevol.agentsterm`) to be uploaded once in Play Console UI (opt into **Play App Signing** using your CI release keystore as the upload key) before the Android Publisher API unlocks.
2. **Create a Google Cloud service account** (enable the **Google Play Android Developer API** on the project) and download a JSON key.
3. **Grant access in Play Console:** Under **Users and permissions → Invite new users**, add the service account email and grant **Release to testing tracks** (and **View app information**) for `com.appevol.agentsterm`.
4. **Store the key in the `release-signing` GitHub Environment** (raw JSON or base64-encoded):

```bash
gh secret set GOOGLE_PLAY_SERVICE_ACCOUNT_JSON --env release-signing < /path/to/play-service-account.json
```

### Release Signing Key (`release-signing` Environment)

The `publish-release` job runs in the `main`-only GitHub Environment `release-signing` and reads the Ed25519 PKCS#8 PEM private key from the `DAEMON_RELEASE_SIGNING_KEY` environment secret. `python3 -m infra publish-releases` (`infra/release/publish.py`) verifies that the private key derives the exact public key committed in `daemon/src/release_signing.pub` (and mirrored in `daemon/installer/install.sh`) before signing and uploading `.sha256.sig` assets.

To generate or rotate the signing keypair:

```bash
python3 scripts/release_signing.py keygen --out /tmp/agentsterm-release-signing.pem --pub-out daemon/src/release_signing.pub
# Store /tmp/agentsterm-release-signing.pem in the main-only `release-signing` GitHub Environment secret `DAEMON_RELEASE_SIGNING_KEY`,
# update DEFAULT_RELEASE_SIGNING_PUBKEY in daemon/installer/install.sh to match, then securely delete /tmp/agentsterm-release-signing.pem.
```

Each official release pins `BuildConfig.DAEMON_RELEASE_BASE_URL` to its own GitHub Release tag so every released APK bootstraps the exact daemon binary built from the same commit.

- **Always-latest verified APK:** `https://github.com/AppEvol/agents-term/releases/latest/download/AgentsTerm-debug.apk`
- **Legacy rolling tag link (also kept in sync):** `https://github.com/AppEvol/agents-term/releases/download/latest/AgentsTerm-debug.apk`
