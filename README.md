# AgentsTerm

[![Main Release](https://github.com/AppEvol/agents-term/actions/workflows/main_release.yml/badge.svg?branch=main)](https://github.com/AppEvol/agents-term/actions/workflows/main_release.yml)
[![CI Avg (5 runs)](https://appevol.github.io/agents-term/badges/ci-runtime.svg)](https://appevol.github.io/agents-term/ci-runtime.html)
[![Tests](https://appevol.github.io/agents-term/badges/tests.svg)](https://appevol.github.io/agents-term/)
[![Recovered on Retry](https://appevol.github.io/agents-term/badges/recovered.svg)](https://appevol.github.io/agents-term/flakiness.html)
[![Bug Catches](https://appevol.github.io/agents-term/badges/bug-catches.svg)](https://appevol.github.io/agents-term/test-roi.html)
[![Pass Rate](https://appevol.github.io/agents-term/badges/pass-rate.svg)](https://appevol.github.io/agents-term/)
[![Suites](https://appevol.github.io/agents-term/badges/suites.svg)](https://appevol.github.io/agents-term/)
[![Test Duration](https://appevol.github.io/agents-term/badges/duration.svg)](https://appevol.github.io/agents-term/)
[![Benchmarks](https://appevol.github.io/agents-term/badges/benchmarks.svg)](https://appevol.github.io/agents-term/benchmarks.html)
[![Macrobenchmarks](https://appevol.github.io/agents-term/badges/macrobenchmarks.svg)](https://appevol.github.io/agents-term/macrobenchmarks.html)
[![Daemon Traces](https://img.shields.io/badge/Perfetto-Daemon%20Traces-1a73e8)](https://appevol.github.io/agents-term/traces/)
[![Allure 3 Dashboard](https://img.shields.io/badge/Allure%203-Test%20Dashboard-6f42c1)](https://appevol.github.io/agents-term/)

Android app for running persistent coding agents (**Antigravity (`agy`)**, **Claude Code (`claude`)**, **Codex (`codex`)**, and **Shell**) on your Linux VM over [Tailscale](https://tailscale.com/).

Sessions run inside a lightweight daemon on your VM, so agents keep working even when you leave the app or lock your phone.

<table align="center">
  <tr>
    <td align="center" width="220">
      <a href="https://github.com/AppEvol/agents-term/releases/download/official/AgentsTerm-release.apk">
        <img src="android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="Download AgentsTerm Official Release APK" width="88" /><br />
        <strong>Official APK (Recommended)</strong>
      </a><br />
      <sub>Stable release channel</sub>
    </td>
    <td align="center" width="220">
      <a href="https://github.com/AppEvol/agents-term/releases/latest/download/AgentsTerm-debug.apk">
        <img src="android/app/src/debug/res/mipmap-xxxhdpi/ic_launcher.png" alt="Download AgentsTerm Nightly Debug APK" width="88" /><br />
        <strong>Debug APK (Nightly)</strong>
      </a><br />
      <sub>Latest from <code>main</code> · installs side-by-side</sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="docs/images/app-demo.gif" alt="AgentsTerm Android app demo showing persistent Claude Code, Codex, and Antigravity tabs running in parallel, live theme switching, mid-tab model switching and usage limits, live debug-dump performance analysis, and an interactive Shell PTY terminal" width="320" />
</p>

## What You Need

- **Android phone or tablet** (Android 7.0+) with **Tailscale** installed and signed in.
- **Linux VM** (`x86_64` or `aarch64`) on the same Tailscale tailnet with **Tailscale SSH** enabled (recommended) or standard SSH access.
- **Coding agent CLIs** you want to use (`agy`, `claude`, `codex`) installed on the VM's `PATH` and signed in (or use a **Shell** tab).

## Quick Start (Recommended: Tailscale)

### 1. Install the Android app

Download and open the latest verified APK on your Android device (or upload the Play App Bundle to Google Play Console):

- **Official Release APK (recommended):** <https://github.com/AppEvol/agents-term/releases/download/official/AgentsTerm-release.apk> (Play Store App Bundle: <https://github.com/AppEvol/agents-term/releases/download/official/AgentsTerm-release.aab>)
- **Nightly Debug APK (optional):** <https://github.com/AppEvol/agents-term/releases/latest/download/AgentsTerm-debug.apk> — tracks `main` and installs side-by-side as **AgentsTerm Debug** (`com.appevol.agentsterm.debug`) with separate app data.

If prompted by Android, allow installing apps from your browser or file manager.

### 2. Enable Tailscale on both devices

Connect both your phone and your Linux VM to the same Tailscale tailnet. On the VM, confirm its Tailscale address and enable Tailscale SSH:

```sh
tailscale ip -4            # prints your VM's 100.x.y.z address
sudo tailscale set --ssh   # recommended for passwordless setup
```

### 3. Connect and set up your VM from the app

Open **AgentsTerm** on the **SSH Auto-Setup** tab:

1. Enter your VM's **Tailscale IP or MagicDNS host** (for example `100.71.219.26` or `dev-vm`) and **VM SSH Username**.
2. Keep **Tailscale SSH** selected (or choose **Private Key** / **Password** if you use OpenSSH instead).
3. Tap **SSH & Bootstrap VM**.

AgentsTerm connects over SSH, installs and verifies the VM daemon automatically, starts it in the background, and opens your workspace.

> **Already running the daemon?** Switch to **Direct / URI**, run `~/.agents-term/bin/agentsterm-daemon pairing` on your VM, and tap **Paste Pairing URI from Clipboard** (or enter the Tailscale IP, port, and bearer token manually). See [VM Daemon Setup & Operations](docs/vm-daemon.md) for manual installation.

## Basic Usage

- **Create a tab:** Tap **New Tab** (`+`) in the bottom tab strip, choose an agent (`Antigravity`, `Claude Code`, `Codex`, or `Shell`), browse or filter to a working directory on your VM, pick a model and tool permission mode, and tap **Create Tab**.
- **Switch or manage tabs & VMs:** Tap pills in the **bottom tab strip** to switch quickly, or **long-press** any tab pill/drawer row for quick actions (Rename, Pin/Unpin, Done/Active, Permission mode, Close). Open the **tabs drawer** (top-left) to search all open and closed tabs, reopen **Recently closed** tabs, or switch between saved VMs in one tap.
- **Send, queue, or interrupt:** Type in the composer to chat or run commands (with inline and display TeX math rendering in Markdown replies). Sending while an agent is busy queues the message; **hold the stop button** to interrupt a running turn. Tap `+` to attach photos, screenshots, or files to coding agents.
- **Message actions:** Long-press any message to **Reply** (quotes into the composer and sends reply context to the agent), **Edit** a sent user message to restart the conversation from that point, **Forward** (prefills another open tab's draft or shares via Android), **Copy**, **Select text** (partial selection), **Select** (multi-message copy/forward), inspect **Info**, or **Pin / Unpin** messages to the pinned banner with quick jump-to-message navigation.
- **Notes, Reminders & Alarms:** Tap **Notes** in the bottom tab strip for phone-first autosaving [notes and reminders](docs/reminders.md) with flexible schedules, Android alarms, and **Agent** checkout so an agent tab can read or edit attached notes live.
- **Watch the VM's desktop:** When an agent starts the VM's [virtual desktop](docs/virtual-desktop.md) for browser or GUI work (or via `/browser`), a live **Desktop** pane appears above the chat. Tap it for a full-screen view with pinch-to-zoom, where **Control** lets you tap and type on the desktop yourself (a 2FA prompt or a CAPTCHA, for example), or open **More options (`⋮`) → Desktop** to start or stop it yourself (needs TigerVNC on the VM).
- **Change models & settings:** Tap the **model picker** in the top bar to switch models or check usage limits. Open **More options (`⋮`) → Settings & Debug** to pick a theme, edit your VM connection, or copy a setup autofill link for future reinstalls.

## Troubleshooting

- **Can't reach the VM:** Make sure Tailscale is connected on both your phone and VM, and that your VM firewall allows TCP port `7501` on the `tailscale0` interface.
- **Agent shows `not found`:** Install the agent CLI in `~/.local/bin` or `/usr/local/bin` so it is on `PATH`, and sign in on the VM.
- **SSH host key mismatch:** If you rebuilt your VM, tap **Trust New Host Key & Retry** in the bootstrap console.

For token rotation, manual daemon setup, and other VM issues, see [VM Daemon Setup & Operations](docs/vm-daemon.md).

## Documentation

- [VM Daemon Setup & Operations](docs/vm-daemon.md) — Manual installation, service persistence, CLI commands, token rotation, and troubleshooting
- [Daemon API Contract](docs/daemon-api.md) — HTTP and WebSocket protocol between the app and VM daemon
- [Architecture](docs/architecture.md) — System topology, `$HOME/.agents-term/` layout, and tab storage
- [Testing Guide](docs/testing.md) — Testing philosophy, full test landscape (unit/UI, PBT, TLA+, fuzzing, crash-consistency, soak, E2E, benchmarks), static checks, and CI gating
- [Development & Releases](docs/development.md) — Local toolchains, emulator setup, live Perfetto tracing, building the Android APK, and verified releases
- [Virtual Desktop](docs/virtual-desktop.md) — Watching agents use a browser or GUI apps on the VM live, VM setup, stream format, and security notes
- [Notes & Reminders](docs/reminders.md) — Phone-first notes, flexible schedules, Android alarms, and agent checkout/locking
- [Live Debugging](docs/live-debugging.md) — Inspecting and driving the app from VM agents (`agents_term_app_cli`)
- [Test Dashboard (Allure 3)](https://appevol.github.io/agents-term/) — Live test results, per-suite metrics, and multi-run trend history from `main`
- [CI Runtime Dashboard](https://appevol.github.io/agents-term/ci-runtime.html) — Rolling 5-run average code CI wall-clock duration, trend chart, and recent GitHub Actions run timings
- [CI Test ROI & Bug Catches](https://appevol.github.io/agents-term/test-roi.html) — Records of tests catching bugs on work branches (`pull_request`) and the merge queue (`merge_group`), paired with CI cost and flake rates
- [Performance Dashboard (Microbenchmarks)](https://appevol.github.io/agents-term/benchmarks.html) — Android Jetpack Microbenchmark median/min/max latency, allocation counts, and 30-run trends from `main`
- [Performance Dashboard (Macrobenchmarks)](https://appevol.github.io/agents-term/macrobenchmarks.html) — Android Jetpack Macrobenchmark cold startup and UI scrolling/tab-switching frame timing (P50/P90/P95/P99) trends from `main`
- [Privacy Policy](https://appevol.github.io/agents-term/privacy/) — AgentsTerm privacy policy ([source](docs/privacy/index.html))
