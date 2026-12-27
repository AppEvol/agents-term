# Google Play Store Listing & Review Prep

Ready-to-paste copy, graphic specs, and questionnaire answers for submitting **AgentsTerm** (`com.appevol.agentsterm`) to Google Play **Closed testing**, **Open testing**, and **Production**.

---

## 1. Main Store Listing

- **App name (≤30 chars):**
  ```text
  AgentsTerm
  ```
- **Short description (≤80 chars):**
  ```text
  Mobile terminal & workspace for AI coding agents running on your own Linux VM.
  ```
  *(78 characters)*
- **Full description (≤4000 chars):**
  ```text
  AgentsTerm is an open-source mobile workspace and terminal for steering AI coding agents running on your own Linux VM.

  Connect directly over your private Tailscale network or SSH — with zero third-party cloud relay, no developer accounts, and no telemetry.

  Key Features
  • Multi-tab AI agent chat: Run and monitor Claude Code, Codex, Antigravity, or persistent shell sessions in parallel tabs on your VM.
  • Fast Markdown, code & math rendering: Read streaming responses with syntax-highlighted code blocks, tables, LaTeX equations, inline images, and interactive HTML artifacts.
  • Interactive PTY terminal: Drop into a full Linux terminal powered by libghostty-vt whenever you need direct shell control.
  • Live virtual desktop viewer: Watch and interact with browser or GUI tasks running on your VM right from your phone.
  • Notes & scheduled reminders: Keep persistent notes linked to agent tabs with on-time reminder alarms.
  • One-tap SSH VM bootstrap: Automatically installs and updates the lightweight Rust VM daemon (agentsterm-daemon) over SSH with zero root required.
  • Private by design: Connects directly to your own VM. No developer servers, ads, or analytics.

  Requirements
  • A Linux VM or machine accessible via Tailscale or SSH (x86_64 or aarch64).
  ```
- **Category:** Tools (or Developer Tools / Productivity)
- **Privacy Policy URL:**
  ```text
  https://appevol.github.io/agents-term/privacy/
  ```
- **Website / Source:**
  ```text
  https://github.com/AppEvol/agents-term
  ```

---

## 2. Graphic Assets

Generated in this directory and ready to upload in Play Console:

- **App icon (512×512 PNG, 32-bit):** [icon-512.png](icon-512.png)
- **Feature graphic (1024×500 PNG):** [feature-graphic-1024x500.png](feature-graphic-1024x500.png)
- **Phone screenshots (2–8 required, 16:9 or 9:16, min 320 px):** Capture 2–4 clean screenshots directly from the app on your phone (e.g., workspace chat with markdown/code, drawer with tabs, interactive PTY terminal, and Notes/Reminders).

---

## 3. App Content Questionnaires

### Data Safety
- **Does your app collect or share any of the required user data types?** **No.**
  - AgentsTerm connects directly from the user's device to the user's own self-hosted Linux VM. AppEvol operates no backend servers, accounts, analytics, or advertising SDKs.
  - Note: Android's `network_security_config.xml` permits cleartext HTTP so users can reach local/Tailscale WireGuard VMs (`100.x.y.z` / `.ts.net` / RFC1918 LAN) where traffic is encrypted at the Tailscale/WireGuard transport layer or over SSH.

### App Access (Reviewer Instructions — Option B: Test VM)
Select **All or some functionality in my app is restricted** and add one instruction entry:

- **Name:** `Test VM Connection`
- **Username / Host / Pairing URI:** *(paste your temporary reviewer VM's `agentsterm://connect?host=...&port=7501&token=...` link or SSH host/user/password)*
- **Additional instructions:**
  ```text
  AgentsTerm connects to a user's Linux VM running agentsterm-daemon.
  1. On the Connect screen, tap "Direct URI" and paste the pairing URL above (or enter the Host, Port, and Token manually), then tap "Connect".
  2. Once connected, you can open existing tabs, send a shell or agent prompt, open the drawer to switch tabs, open the Notes & Reminders screen to schedule a reminder, and browse Settings.
  ```

### Ads / Content Rating / Target Audience / Declarations
- **Ads:** No, my app does not contain ads.
- **Target audience:** 18+ (developer tool).
- **Content Rating (IARC):** Complete questionnaire (Utility / Developer Tool, no violence, no UGC hosted by developer).
- **News / COVID / Government / Financial / Health apps:** No for all.

---

## 4. Foreground Service & Special Permission Declarations

Official Play release builds omit `FOREGROUND_SERVICE_MEDIA_PROJECTION` and `ScreenRecordingService` completely (enforced by CI in `infra/release/verify_apk.py`).

Play Console will still ask for declarations for the **Reminders** feature (`android/feature/reminders/src/main/AndroidManifest.xml`):

- **`FOREGROUND_SERVICE_MEDIA_PLAYBACK` (`ReminderAlarmService`):**
  - *Justification:* Plays user-configured ringing alarm audio continuously in the foreground when a user-scheduled reminder fires until the user snoozes or dismisses it, with an ongoing notification showing snooze/dismiss actions.
  - *Demo video:* [reminders-alarm-demo.mp4](reminders-alarm-demo.mp4) — direct HTTPS URL for Play Console:
    `https://raw.githubusercontent.com/AppEvol/agents-term/main/docs/play-store/reminders-alarm-demo.mp4`
- **`USE_FULL_SCREEN_INTENT` & `SCHEDULE_EXACT_ALARM`:**
  - *Justification:* Used exclusively for user-scheduled reminder alarms so time-sensitive reminders ring on time and can present a dismiss/snooze alarm screen when the user opts into the permission in Android Settings.
