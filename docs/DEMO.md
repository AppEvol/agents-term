Here is the demo script for you to follow:

This script showcases AgentsTerm's end-to-end mobile multi-agent workflow:
running Claude Code and Codex in parallel, live cross-tab awareness, mid-tab
model switching, live app debug-dump performance analysis, live theme & debug
settings, and an interactive native PTY terminal (`libghostty-vt`). It is
designed to be **non-destructive, repeatable, and comfortably under 4 minutes**
so it fits cleanly inside a 5-minute 30 fps screen recording.

## Setup & Execution Rules

- **Check readiness first:** Run `agents_term_app_cli status` and verify
  `ready: true` and `controlReady: true` (and `recordingEnabled: true` if the
  user asked to record the demo). See `~/.agents-term/live-debugging.md`.
- **Optional 30 fps screen recording:** If the user asked to record the demo,
  tell them before starting that Android will prompt for permission, then run:
  `agents_term_app_cli record start --max-duration 300 --fps 30`
  Wait for `record start` to return `state: "recording"` before beginning
  Step 1. At Step 7, run `agents_term_app_cli record stop` to download the MP4
  and share the saved file path.
- **Record starting state:** Run `agents_term_app_cli state` once at the start
  to note:
  - `demo_tab_id`: the current `demo` tab's ID (so you can switch back to it in
    Step 7).
  - `start_theme`: `result.ui.theme` (e.g. `retro_desktop`, so you restore it
    after the Settings theme preview).
  - Verify open tab count is `<= 7` (the daemon caps open tabs at 10, and this
    demo creates 3 new tabs: Claude Code, Codex, and Shell PTY).
- **Synchronize with `wait`, never bare `--settle`:** In `agents_term_app_cli`,
  `--settle` ONLY sleeps when `-s/--screenshot` is also passed. After any tap
  that opens or closes a sheet, menu, drawer, or screen, always wait for the
  target element with `agents_term_app_cli wait --tag <tag>` (or `--text` /
  `--gone`). Use brief ~1–1.5 s pacing pauses between visible viewer beats so
  the demo feels smooth and easy to read rather than rushed.
- **Never send `key back` blindly on the main workspace screen:** An extra Back
  press with no overlay, menu, sheet, Settings screen, or soft keyboard open
  backgrounds AgentsTerm and interrupts the demo.
  - Prefer explicit controls whenever available: tap `settings_back_button` to
    leave Settings, and tap `drawer_tab_<tab_id>` directly to pick a tab and
    close the Tabs drawer in one move.
  - Only send `key back` after `agents_term_app_cli ui --brief` confirms either
    `window=1` is present or the soft keyboard is visibly open (`composer_input`
    center is near mid-screen, `y < 1600`, instead of near the bottom).
- **Send prompts with `send_button`, not `--submit`:** `composer_input` is
  multiline, so send chat prompts with:
  1. `agents_term_app_cli type "<prompt>" --tag composer_input --replace`
  2. `agents_term_app_cli tap --tag send_button`
- **Switch tabs reliably even when `quick_tab_strip` overflows:** With 4+ tabs
  open, older tabs scroll off the left edge of `quick_tab_strip`. Check
  `ui --brief`: if `quick_tab_<tab_id>` is visible, tap it directly; otherwise
  tap `open_drawer_button`, `wait --tag drawer_tab_<tab_id>`, and tap
  `drawer_tab_<tab_id>`.
- **Keep narration light and clean:** Before opening a menu, sheet, or Settings
  from a chat tab (Steps 1–5), you may optionally type a short 1-line cue into
  `composer_input` (`--replace`), pause ~1.2 s, and clear it (`--replace ""`)
  before tapping. Never try to narrate via `composer_input` on a PTY tab (there
  is no composer there) and do **not** narrate before Step 7's closing line.
- **Do not queue prompts onto your own running `demo` tab:** If you are driving
  this demo from inside the `demo` tab, sending a message to `demo` queues it
  behind your active turn. Launch the demo work in the new Claude Code, Codex,
  and Shell PTY tabs so the recording stays clean with no `interrupted` banners.

## Demo Steps

1) **Launch Claude Code (`Opus 5.5`) for security bug triage:**
   Starting from the `demo` tab in the `agents-term` repo
   (`/home/ned/projects/agents-term`):
   - Tap `quick_tab_new_button` and run `wait --tag agent_option_claude`.
   - Tap **Claude Code** (`agent_option_claude`) and pause ~1 s so viewers see
     the working directory picker (`agents-term`), live model throughput chips
     (`Opus 5.5 · ... tokens/s`), and Tool Permission Mode (`Full Access`).
   - Ensure the working directory is `/home/ned/projects/agents-term` (if it
     starts in your home folder, tap `projects` then `agents-term`, or replace
     `new_tab_cwd_input` with `/home/ned/projects/agents-term`).
   - Select **Opus 5.5** (`new_tab_model_claude-opus-5-5`) if not already
     selected, scroll down inside the sheet (`scroll down --amount 0.8`),
     `wait --tag create_tab_button`, and tap `create_tab_button`.
   - `wait --tag composer_input`, record the new `claude_tab_id` from `state`,
     and send:
     `"Can you give me the list of high priority security bugs in this repo?"`
   - Pause ~1.5 s to show Claude Code streaming (`Working` badge and tool call
     group), then immediately move to Step 2 while it runs in the background.

2) **Launch Codex (`GPT-6-Sol`) for live cross-tab awareness:**
   - Tap `quick_tab_new_button` and `wait --tag agent_option_codex`.
   - Tap **Codex** (`agent_option_codex`), confirm `agents-term` cwd and the
     default **GPT-6-Sol** model, scroll down (`scroll down --amount 0.8`),
     `wait --tag create_tab_button`, and tap `create_tab_button`.
   - `wait --tag composer_input`, record the new `codex_tab_id` from `state`,
     and send:
     `"Can you tell me what other tabs are doing?"`
   - Pause ~1.5 s as Codex starts calling `agents_term_app_cli state` to inspect
     the live workspace.

3) **Tour the Tabs Drawer and Settings (Appearance, Live Themes, VM Connection, Debug Sharing):**
   While Claude Code and Codex work in parallel:
   - **Tabs Drawer:** Tap `open_drawer_button` and `wait --tag drawer_new_tab_button`.
     Pause ~2 s so viewers see all parallel tabs, live `Working` / `Finished` /
     `Safe to close` badges, model names, task summaries, and `Close finished`
     (`drawer_close_finished_button`). Close the drawer (`ui --brief` confirm
     `window=1`, or tap `drawer_tab_<codex_tab_id>` directly).
   - **Settings & Live Theme Preview:** Tap `overflow_menu_button`,
     `wait --tag menu_app_settings`, tap `menu_app_settings`, and
     `wait --tag settings_back_button`.
     - Pause ~1.5 s on **Appearance** (`Retro Desktop`, `Midnight`, `Daylight`,
       `The 90s Hacking`, `Match system`).
     - Demonstrate instant theme switching: tap `theme_option_hacking_90s`,
       pause ~1.5 s so viewers see the green-phosphor CRT look, then tap
       `theme_option_<start_theme>` (typically `theme_option_retro_desktop`) to
       restore the original theme and pause ~1 s.
   - **VM Connection & Debug Log Sharing:** Scroll down smoothly
     (`scroll down --amount 0.65`, pausing ~1.5 s per scroll) to show:
     - **VM Connection** (live daemon version, self-update, rollback, setup
       autofill link) and **PTY shell theme**.
     - **Debug Log Sharing** (`Share debug logs to VM`, `Include screenshot`,
       `Include Android logcat`, `Auto-upload on errors`, `Allow VM agents to
       inspect the app`, `Allow VM agents to control the app`, and `Allow VM
       agents to record the screen`).
   - Tap `settings_back_button` and `wait --tag quick_tab_new_button` to return
     cleanly to the workspace.

4) **Review Claude Code's security findings and request a design plan for `#204`:**
   - Poll `agents_term_app_cli state` until `claude_tab_id` reaches `status`
     `done` or `idle` (up to ~90 s).
   - Switch to `claude_tab_id` (`quick_tab_<claude_tab_id>`, or via
     `open_drawer_button` -> `drawer_tab_<claude_tab_id>`). Ensure the keyboard
     is closed.
   - Pause ~1.5 s on the **Task Summary** card (`TASK SUMMARY · Finished`) and
     collapsible tool run group, then scroll smoothly through `chat_message_list`
     (`scroll down --amount 0.65`, ~1.2 s pause) to show the P0/P1 Markdown
     security summary (`#204`, `#202`, etc.).
   - Send a read-only follow-up prompt (repo rules make Claude Code read the
     code and present an architectural plan for confirmation without modifying
     files):
     `"Can you please address 204 for me?"`
   - Pause ~1.5 s as Claude Code starts investigating in the background.

5) **Review Codex's cross-tab summary, switch models mid-tab (`GPT-6.2-Astra`), and run live performance analysis:**
   - Poll `state` until `codex_tab_id` reaches `done` or `idle` (up to ~90 s).
   - Switch to `codex_tab_id` and ensure the keyboard is closed. Pause ~2 s so
     viewers can read Codex's live summary of all active tabs on the phone.
   - **Mid-tab Model Picker + Usage:** Tap `model_picker_chip` and
     `wait --tag model_picker_usage_button`. Pause ~1.2 s so viewers see live
     `tokens/s` throughput per model, tap `model_picker_usage_button` briefly
     (~1.2 s) if usage windows are available, then tap
     `model_option_gpt-6.2-astra` so the `Model: GPT-6.2-Astra` toast appears
     and the sheet closes.
   - Send Codex's live debugging prompt (analyzes a fresh dump without filing
     duplicate GitHub issues):
     `"Can you take a debug dump and analyze what are the top performance issues on the app you are seeing?"`
   - Pause ~1.5 s as Codex captures a live debug dump from the phone in the
     background.

6) **Interactive Shell PTY mode demo (opening `/tmp`):**
   While Claude Code and Codex finish their deeper background turns:
   - Tap `quick_tab_new_button` and `wait --tag agent_option_shell`.
   - Tap **Shell (`bash`)** (`agent_option_shell`) and
     `wait --tag new_tab_shell_mode_pty`.
   - Tap **Interactive terminal (PTY)** (`new_tab_shell_mode_pty`) and pause
     ~1 s so viewers see the mode toggle.
   - Set the working directory to `/tmp`:
     `agents_term_app_cli type "/tmp" --tag new_tab_cwd_input --replace`
   - Scroll down inside the New Tab sheet (`scroll down --amount 0.8`; repeat
     once if the soft keyboard is open) until `create_tab_button` is visible
     (`wait --tag create_tab_button`), then tap `create_tab_button`.
   - Run `wait --tag pty_terminal_workspace` and pause ~1.2 s so viewers see
     `Terminal · tmp` open at the `/tmp` bash prompt with the mobile extra-keys
     toolbar (`Tab`, `Ctrl`, `^C`, `Esc`, arrows, `Alt`).
   - **Type live interactive commands into the PTY:** Because
     `TerminalImeInputView` is a raw Android view (not a Compose editable text
     field), `agents_term_app_cli type` does not type into the terminal canvas.
     Instead, stream keystrokes into the live PTY session over
     `WS /api/tabs/<pty_tab_id>/pty` using Python's standard library (keep
     directory output bounded with `head -n 15` so large `/tmp` folders stay
     readable on a phone screen):

     ```bash
     python3 - <<'PY'
     import base64, json, os, socket, struct, time, urllib.request

     cfg = json.load(open(os.path.expanduser("~/.agents-term/config.json")))
     host = "127.0.0.1" if cfg.get("host") in (None, "0.0.0.0", "::") else cfg["host"]
     port = int(cfg.get("port", 7501))
     token = cfg["token"]

     req = urllib.request.Request(
         f"http://{host}:{port}/api/tabs",
         headers={"Authorization": f"Bearer {token}"},
     )
     tabs = json.loads(urllib.request.urlopen(req).read())["tabs"]
     pty_tabs = [
         t for t in tabs
         if t.get("agent") == "shell" and t.get("shellMode") == "pty" and t.get("cwd") == "/tmp"
     ]
     tab_id = sorted(pty_tabs, key=lambda t: t.get("createdAt", 0))[-1]["id"]

     s = socket.create_connection((host, port), timeout=5)
     key = base64.b64encode(os.urandom(16)).decode()
     s.sendall((
         f"GET /api/tabs/{tab_id}/pty?token={token} HTTP/1.1\r\n"
         f"Host: {host}:{port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
         f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
     ).encode())
     resp = b""
     while b"\r\n\r\n" not in resp:
         resp += s.recv(4096)
     assert b"101 " in resp.splitlines()[0], resp.splitlines()[0]

     def send_bin(data: bytes):
         mask = os.urandom(4)
         n = len(data)
         hdr = bytearray([0x82])
         if n < 126:
             hdr.append(0x80 | n)
         elif n < 65536:
             hdr.extend([0x80 | 126, *struct.pack("!H", n)])
         else:
             hdr.extend([0x80 | 127, *struct.pack("!Q", n)])
         hdr.extend(mask)
         s.sendall(bytes(hdr) + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

     def type_cmd(cmd: str, delay: float = 0.03):
         for ch in cmd:
             send_bin(ch.encode())
             time.sleep(delay)
         send_bin(b"\r")

     time.sleep(0.4)
     type_cmd("pwd", 0.04)
     time.sleep(0.8)
     type_cmd("ls --color=always -lah | head -n 15", 0.03)
     time.sleep(1.2)
     type_cmd("printf '\\033[1;36m=== AgentsTerm Interactive PTY ===\\033[0m\\n\\033[32mLive bash + truecolor in %s\\033[0m\\n' \"$PWD\"", 0.02)
     time.sleep(1.2)
     s.close()
     PY
     ```

   - Tap `pty_key_up` once and pause ~1 s to show the mobile extra-keys bar
     recalling shell history live on screen, then tap `pty_key_ctrl_c` to
     return to a clean prompt.

7) **Walk through completed Codex & Claude Code tabs, then close on `demo` (NO narration before closing):**
   - Poll `agents_term_app_cli state` until both `codex_tab_id` and
     `claude_tab_id` reach `status` `done` or `idle` (use a sensible timeout,
     e.g. ~3 minutes total, so the demo finishes cleanly inside a 5-minute
     recording).
   - **Codex (`GPT-6.2-Astra`) walkthrough:** Switch to `codex_tab_id`, ensure
     the keyboard is closed, scroll up to the start of the performance response
     if needed, then scroll smoothly down through `chat_message_list`
     (`--amount 0.65`, ~1.2 s pauses) to showcase the captured debug dump ID
     and ranked performance findings.
   - **Claude Code (`Opus 5.5`) walkthrough:** Switch to `claude_tab_id`,
     ensure the keyboard is closed, and scroll smoothly down through
     `chat_message_list` (`--amount 0.65`, ~1.2 s pauses) to showcase the
     structured `#204` security fix plan.
   - **Closing message on `demo`:** Switch back to `demo_tab_id` (via
     `quick_tab_<demo_tab_id>` if visible, otherwise `open_drawer_button` ->
     `drawer_tab_<demo_tab_id>`). Without typing any narration beforehand, type
     into `composer_input` (`--replace`) and leave it displayed (do **not** hit
     send):
     `"AgentsTerm: Claude Code, Codex, Antigravity, and live PTY terminals — all in parallel from your phone."`
   - Pause ~1.5 s. If a screen recording was started for this demo, stop and
     download it with `agents_term_app_cli record stop` and report the saved
     MP4 path.

8) **Demo end.**

## Quick Reference — Verified UI Test Tags

- **Workspace & navigation:** `open_drawer_button`, `quick_tab_new_button`,
  `top_debug_dump_button`, `overflow_menu_button`, `menu_app_settings`,
  `menu_recently_closed_tabs`, `quick_tab_<tab_id>`, `tab_task_summary_card`
- **Tabs drawer:** `drawer_new_tab_button`, `drawer_close_finished_button`,
  `drawer_tab_<tab_id>`, `drawer_recently_closed_button`,
  `drawer_app_settings_button`
- **New Tab sheet:** `agent_option_agy`, `agent_option_claude`,
  `agent_option_codex`, `agent_option_shell`, `new_tab_shell_mode_command`,
  `new_tab_shell_mode_pty`, `new_tab_cwd_input`, `parent_folder_button`,
  `new_tab_model_default`, `new_tab_model_claude-opus-5-5`,
  `new_tab_model_gpt-6.2-astra`, `new_tab_permission_full-access`,
  `new_tab_name_input`, `create_tab_button`
- **Chat, model picker & composer:** `chat_message_list`, `tool_run_header`,
  `model_picker_chip`, `model_picker_usage_button`, `model_option_default`,
  `model_option_gpt-6.2-astra`, `composer_input`, `send_button`,
  `remove_queued_<id>`
- **Settings & themes:** `settings_back_button`, `theme_option_retro_desktop`,
  `theme_option_midnight`, `theme_option_daylight`, `theme_option_hacking_90s`,
  `theme_option_system`, `debug_sharing_switch`,
  `debug_remote_inspection_switch`, `debug_remote_control_switch`,
  `debug_remote_recording_switch`
- **Interactive PTY terminal:** `pty_terminal_workspace`, `pty_terminal_canvas`,
  `pty_control_toolbar`, `pty_key_tab`, `pty_key_ctrl`, `pty_key_ctrl_c`,
  `pty_key_esc`, `pty_key_up`, `pty_key_down`, `pty_key_left`, `pty_key_right`,
  `pty_key_alt`
