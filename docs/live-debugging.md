# Live Debugging AgentsTerm (Agent Guide)

AgentsTerm includes a live inspection and UI-control CLI (`agents_term_app_cli`, also available as `agentsterm-daemon app`) and debug dump uploader so coding agents running on the VM can inspect or drive the Android app while a human uses it on their phone.

```text
agent ─▶ agents_term_app_cli ─HTTP─▶ daemon (/api/app/*) ─WS─▶ Android app
```

The daemon passes each command to the app over the WebSocket the app already holds, so nothing listens on the phone. Run `agents_term_app_cli --help` (or `agents_term_app_cli help <command>`) anytime for full usage, options, and workflow guidance.

## Prerequisites

1. The Android phone is connected to the AgentsTerm VM daemon.
2. The user enabled **Settings > Debug sharing > Share debug logs to VM** and **Allow VM agents to inspect the app**.
   - Logcat and screenshots also respect the **Include Android logcat** and **Include screenshot** toggles.
   - UI control commands (`tap`, `long-press`, `swipe`, `scroll`, `type`, `key`) also require **Allow VM agents to control the app**. Without it they exit `3` with `control_disabled`.
   - Screen recording (`record`) also requires **Allow VM agents to record the screen**. Without it, it exits `3` with `recording_disabled`. The user also approves every recording in an Android dialog.
3. Always run `agents_term_app_cli status` first. Exit code `3` means the app is disconnected or inspection/control is turned off — ask the user to connect/enable it rather than retrying in a loop.

## Live Inspection Commands

The static `agentsterm-daemon` binary provides the `app` subcommand and installs the `~/.agents-term/bin/agents_term_app_cli` symlink. Connection details are loaded read-only from `~/.agents-term/config.json` (respecting `AGENTSTERM_HOME`; override with `--host/--port/--token/--config` or `AGENTS_TERM_HOST/PORT/TOKEN`).

```bash
agents_term_app_cli status                       # Check connection & opt-in (exit 3 if not ready)
agents_term_app_cli ping                         # Round-trip ping to the app
agents_term_app_cli ui --brief                   # Indented DOM-like UI tree (alias: --tree; no screenshot toast)
agents_term_app_cli ui --tree --bounds           # Include [l,t..r,b] bounds on every node
agents_term_app_cli ui --all-windows --brief     # Include background windows obscured by a modal
agents_term_app_cli state --pretty               # Screen, activeModal, drawer, IME, focus, serverCapabilities, ptySessions
agents_term_app_cli logs --limit 50              # In-app debug events (http/ws/ssh/ui/lifecycle/error/app_state)
agents_term_app_cli logs --category error --category ws --since 1795536750000
agents_term_app_cli logs --grep timeout          # Substring match across event/detail/payload
agents_term_app_cli logs -f                      # Follow live events (one JSON object per line)
agents_term_app_cli logcat --lines 800 --raw     # Android logcat for the app process
agents_term_app_cli crash --raw                  # Last uncaught exception stack trace, if any
agents_term_app_cli screenshot                   # Visual/layout check PNG (saved to ~/.agents-term/tmp/; shows phone toast)
agents_term_app_cli artifact-preview --file page.html  # Render an HTML artifact in the phone's WebView, off screen
agents_term_app_cli dump --note "repro context"  # Upload full bundle to ~/.agents-term/debug-dumps/latest/
agents_term_app_cli record start                 # Ask the user to approve, then record the screen
agents_term_app_cli record stop                  # Stop and download the video (saved to ~/.agents-term/tmp/)
agents_term_app_cli raw ping --args '{}'         # Send any command by name with a JSON args object
```

*(You can also invoke `agentsterm-daemon app <subcommand>` directly.)*

### Enriched `state` Snapshot

`agents_term_app_cli state` returns privacy-safe runtime context without screenshotting or exposing secrets:

- **`state.ui`**: `screen`, `activeModal`, `drawerOpen`, `imeVisible`, `imeHeightPx`, and `focusedNode` (`id`, `tag`, `kind`).
- **`state.workspace.serverCapabilities`**: daemon feature flags (`pty`, `attachments`, `artifacts`, `skills`) and available agent types.
- **`state.workspace.ptySessions`**: per-tab metadata-only PTY telemetry (`connectionState`, `cols`, `rows`, `isAlternateScreen`, `isReplaying`, `exitCode`, `exitSignal`, `isPasswordInput`, `scrollbar`, `appliedSeq` — strictly zero raw terminal bytes or input).

### Exit Codes

Output is JSON on stdout (unless `--raw`, `--brief`, or `--tree`). Failures print `{"ok":false,"code":"...","error":"..."}` on stderr:

| Exit | Meaning | `code` values |
| :--- | :--- | :--- |
| `0` | Success | |
| `1` | Local usage or config error | `bad_config`, `bad_args`, `io_error` |
| `2` | Daemon unreachable, bad token, or daemon too old | `daemon_unreachable`, `unauthorized`, `daemon_unsupported`, `daemon_error` |
| `3` | App not connected or remote inspection/control/recording disabled | `no_app_connected`, `unsupported_app`, `inspection_disabled`, `control_disabled`, `recording_disabled`, `app_disconnected` |
| `4` | App returned an error, timed out, or `wait` gave up | `app_error`, `timeout`, `wait_timeout` |

Right after the app connects or comes back from the background, the daemon waits up to 2 seconds for it to announce itself before answering, so a command sent in that moment is slower rather than failing with `unsupported_app`.

## Driving the App (Tree-First Workflow)

Prefer structural inspection (`ui --brief` / `--tree`), single-RPC post-action feedback (`--ui-diff --brief` / `--ui --brief`), and `wait` over repeated screenshots. Reserve `screenshot` for genuine visual/layout verification so you avoid spamming screenshot toasts on the user's phone.

### Reading the UI State Tree

`ui --brief` (alias `ui --tree`) prints a compact, indented DOM-like tree with header metadata, active-modal filtering, stable `@<id>` node IDs, `#tag` test tags, scrollability ranges, truncation indicators (`…[+N]`), and interactive states:

```bash
agents_term_app_cli ui --brief
# screen=workspace modal=new_tab drawer=closed tab=tab_abc conn=CONNECTED ime=visible(740px) focus=@131
# viewport=1080x2400 active=window[1:dialog,modal] (obscured: window[0:activity]; use --all-windows)
window[1] dialog modal [0,420..1080,2400]:
  @108 region #new_tab_sheet scrollY=0% (can-scroll-down) scrollable:
    @112 heading "New Tab"
    @124 #agent_option_shell "Shell" selected=false clickable
    @131 textfield #new_tab_name_input val="fix-tree" editable focused
    @140 button #create_tab_button "Create Tab" clickable
```

- **Active-modal filtering:** When a modal bottom sheet, dialog, or popup covers the background activity, `ui` and control selectors automatically scope to the active modal window and note `obscured: window[0:activity]; use --all-windows`. Pass `--all-windows` to inspect or target obscured windows.
- **Useful `ui` flags:** `--bounds` (add `[l,t..r,b]` pixel geometry), `--flat` (legacy one-line-per-node output with `[x,y]` centers), `--max-depth N`, `--interactive`, `--unmerged`, `--include-hidden`, `--id @N`, `--tag TAG`, `--text TEXT`, `--within TAG`, `--within-id @N`.
- **Scroll hints:** `scrollY=0% (can-scroll-down)` / `scrollX=...` tell you immediately whether off-screen content exists without taking a screenshot.

### Targeting & Single-RPC Post-Action Diffs

```bash
agents_term_app_cli tap --tag agent_option_shell --ui-diff --brief   # tap by testTag and print structural diff
# tapped @124 #agent_option_shell
# ~ @118 #agent_option_codex: selected true -> false
# ~ @124 #agent_option_shell: selected false -> true
# + @145 #shell_notice "Starts an interactive shell session"

agents_term_app_cli tap --id @124 --ui-diff --brief                  # unambiguous targeting by node ID (124 or @124)
agents_term_app_cli tap --within tab_row_abc --text "Close" --ui-diff --brief  # scoped descendant selector
agents_term_app_cli tap --text "Settings" --ui --brief               # return full settled UI tree in one RPC
agents_term_app_cli tap 980 2200                                     # fallback screenshot-pixel coordinates (or --xy)
agents_term_app_cli long-press --text "Summarize" --duration-ms 1000 --ui --brief
agents_term_app_cli type "Summarize the repo" --tag composer_input --replace --submit --ui-diff --brief
agents_term_app_cli type "ls -la" --tag pty_terminal_input --submit  # also works on focused PTY terminal input
agents_term_app_cli scroll down --tag chat_message_list --ui --brief
agents_term_app_cli swipe 100 1200 900 1200 --hold-ms 150 --ui-diff --brief
agents_term_app_cli key back --ui-diff --brief                       # reports keyboard_hidden | dismissed | navigated | no_effect
agents_term_app_cli key ctrl+c                                       # named keys & chords (ctrl/alt/shift + key)
agents_term_app_cli key shift+tab
agents_term_app_cli wait --tag new_tab_sheet --gone --wait-timeout 5 # poll tree until gone (also supports --id, --within)
```

- **Post-action options on all control commands (`tap`, `long-press`, `swipe`, `scroll`, `type`, `key`):**
  - `--ui`: settles for `--settle SEC` (default `0.6`) on the phone and embeds the post-action `ui` snapshot in the same RPC response.
  - `--ui-diff`: settles and computes a structural diff (`headerChanges`, `windowsAdded`/`windowsRemoved`, `mutated`, `added`, `removed`) in the same RPC response.
  - `--brief` (alias `--tree`): formats `--ui` or `--ui-diff` as compact readable text instead of JSON.
  - `-s ~/.agents-term/tmp/after.png` (`--screenshot`): still available when you specifically need a visual PNG check after an action.
- **Expanded `key` support:** accepts `back`, `enter`, `tab`, `esc`, `backspace`, `delete`, `space`, `up`, `down`, `left`, `right`, `home`, `end`, `pgup`, `pgdn`, and modifier chords (`ctrl+<k>`, `alt+<k>`, `shift+<k>`, e.g. `ctrl+c`, `ctrl+d`, `alt+b`, `shift+tab`), working in both Compose fields and focused Android Views such as the PTY terminal (`#pty_terminal_input`).
- **Privacy invariants:** `ui` and `uiDiff` never expose password field values, `type` text is never echoed or written to debug logs, and `ptySessions` contains only structural metadata.

### QA Testing Workflow

1. Run `agents_term_app_cli status` (expect `controlReady: true`), then `ui --brief` (and `state --pretty` if checking connection/capabilities/PTY status).
2. Walk the flow with `tap` / `type` / `scroll` / `key`, pairing actions with `--ui-diff --brief` (or `--ui --brief`) and `wait` instead of sleeping or screenshotting every step.
3. Check `ime=visible(...)` in `ui --brief` / `--ui-diff` before pressing `key back` to close the keyboard — `type` sets text via Compose semantics and may not open the IME before the next command, so a blind `key back` can dismiss a modal sheet instead (skip `key back` if your target button is already visible).
4. Verify with `ui --brief`, `state`, `logs --category error`, and `crash --raw`.
5. Take a `screenshot` only for visual/layout checks or when capturing a visible bug, followed by `dump --note "<what happened>"`.
6. Clean up any temporary overlays or QA tabs you created and return the app to the user's starting tab when done.

## Recording the Screen

`record` captures a video of the phone screen (MP4, H.264, no audio), for example as evidence of a QA run or to show an animation glitch that a screenshot misses. **Debug builds only:** official Google Play release builds omit `FOREGROUND_SERVICE_MEDIA_PROJECTION` and remote screen recording.

```bash
agents_term_app_cli record start --max-duration 120 --fps 15  # waits up to 75 s for the user to approve
agents_term_app_cli tap --tag send_button               # ...drive the app...
agents_term_app_cli record stop                           # stop and download to ~/.agents-term/tmp/; prints path, bytes, durationMs
agents_term_app_cli record status                       # idle | recording | finished
```

- The app must be in the foreground when the recording starts: Android shows its own "start recording?" dialog and the user has to accept it. Tell the user before you run `record start`. If they decline or do not answer within 60 seconds, the command exits `4`.
- The video is recorded by Android's screen capture, so it shows the whole screen, including the keyboard and system bars. If the user picks "a single app" in the dialog, it shows only that app. Other apps and notifications that appear on screen are recorded too.
- The video uses the same pixel space as `screenshot` (at most 1080 pixels wide).
- `--fps N` sets the frame rate the encoder aims for, from 1 to 60 (default 30). It is a target, not a cap: the video can hold more frames per second when the screen redraws faster, and fewer when the screen is still. A lower rate does not make the file much smaller, because the size depends mostly on the fixed bit rate (about 3 Mbps).
- A recording ends by itself after `--max-duration` seconds (default 60, at most 600), when the user stops it from the notification or the status bar, or when they turn the setting off. `record stop` then downloads what was recorded; `stopReason` says why it ended.
- The phone keeps only the last recording, and `record start` discards it. Download it with `record stop` first.
- The video is downloaded in chunks over the app's WebSocket, at up to about 20 MB per minute of video. Keep recordings short.
- To look at a recording yourself, extract frames from it (for example `ffmpeg -i flow.mp4 -vf fps=2 frame-%03d.png`) and read those.

## Previewing an HTML Artifact

`artifact-preview` (also `agentsterm-daemon artifact preview`) shows an agent what its HTML artifact looks like on the user's phone before it registers it. A desktop browser is not a substitute: the phone's WebView can lay a page out differently.

```bash
agentsterm-daemon artifact preview --file deck.html                    # a file that is not registered yet (saved to ~/.agents-term/tmp/)
agentsterm-daemon artifact preview art_0123456789abcdef                # an artifact already on this tab
agentsterm-daemon artifact preview --file deck.html --wait-ms 4000     # let animations run longer first
```

- The app loads the HTML into a WebView with the artifact viewer's sandbox policy and size, in a window that is fully transparent and ignores touches. Nothing appears on the phone, and the user's screen is not captured: the PNG contains only the page.
- The JSON output has the PNG `path`, `widthPx`/`heightPx`, `pageLoaded`, the `viewport` the page saw in CSS pixels (`scrollHeight` larger than `height` means the page scrolls) and `console`, the page's console output and uncaught script errors.
- It needs **Allow VM agents to inspect the app** and the app in the foreground, like `screenshot`. Exit code `3` means no phone can render it right now, including an app build from before this command existed.
- The page is captured `--wait-ms` after it finishes loading (default 1500, at most 10000). The capture is one frame: there is no tapping or scrolling inside the preview.
- On the Android emulator with software graphics (`-gpu swiftshader_indirect`), reading pixels back while a very heavy page is drawing can freeze the emulator. Simple and moderately animated pages are fine.

## Uploaded Debug Dumps

When the user taps **Upload Debug Dump to VM** (or the top-bar bug icon, or `agents_term_app_cli dump`), the daemon writes a sanitized bundle to `~/.agents-term/debug-dumps/` and updates the symlink:

```text
~/.agents-term/debug-dumps/latest/
├── summary.md      # Overview + user note
├── meta.json       # App version, device, timestamps
├── state.json      # Sanitized workspace/tab snapshot
├── events.ndjson   # In-app event buffer
├── logcat.txt      # Optional Android logcat
├── crash.txt       # Optional last uncaught crash trace
└── screenshot.png  # Optional window screenshot
```

## Protocol

| Direction | Frame |
| :--- | :--- |
| app → daemon (on connect, on toggle) | `{"type":"app_hello","reporter":{"enabled":true,"appVersion":"…","device":"…","commands":[…],"controlEnabled":false,"controlCommands":["tap",…],"recordingEnabled":false}}` |
| daemon → app | `{"type":"app_state_request","requestId":"…","command":"logs","args":{…}}` |
| app → daemon | `{"type":"app_state_response","requestId":"…","ok":true,"result":{…}}` or `"ok":false,"error":"…"` (plus `"code":"recording_disabled"` when that is the reason) |

UI tree & post-action feedback: `ui` returns header metadata + hierarchical `roots` (or flat `nodes` when `flat: true`). Control commands (`tap`, `long_press`, `swipe`, `scroll`, `type`, `key`) accept `after: "ui" | "diff"` and `settleMs` to embed `result.ui` or `result.uiDiff` in one round-trip.

Artifact preview: `artifact_preview` (`html`, optional `waitMs`) returns `pngBase64`, `widthPx`, `heightPx`, `pageLoaded`, `viewport` (`width`, `height`, `devicePixelRatio`, `scrollHeight`), `console` and `webViewVersion`.

Recording commands: `record_start` (`maxDurationSec`, `fps`), `record_stop`, `record_status`, and `record_read` (`recordingId`, `offset`, `length`), which returns one chunk of the finished video as `dataBase64` with `totalBytes` and `eof`.

REST: `GET /api/app/status` and `POST /api/app/command` with body `{"command":"logs","args":{…},"timeoutMs":15000}` (bearer auth).

## Important Rules

- **Screenshots**, `ui`, and control commands require the app to be in the foreground; screenshots show a brief toast on the phone. Other commands may time out if Android freezes a backgrounded app.
- Only drive the app when the task calls for it: the user is holding that phone. Close any temporary overlays or QA tabs you opened and switch back to the user's starting tab when finished.
- **Bearer tokens** are redacted before leaving the phone.
- **Treat `~/.agents-term/` as read-only:** Only `agentsterm-daemon` writes to `~/.agents-term/`. Agents may read state/logs/dumps and execute binaries in `~/.agents-term/bin/`, but must never modify files in `~/.agents-term/` directly.
- **Never restart the running daemon from an AgentsTerm tab:** Agent sessions are child processes of the VM daemon (`agentsterm-daemon.service`). Running `agentsterm-daemon install` or restarting `agentsterm-daemon.service` from inside an agent tab kills your own session. Test daemon changes on a scratch port with a temporary `AGENTSTERM_HOME` instead (`AGENTSTERM_HOME=$(mktemp -d) agentsterm-daemon serve --host 127.0.0.1 --port 7599`).
