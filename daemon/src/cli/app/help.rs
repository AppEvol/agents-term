pub(super) fn main_help(prog: &str) -> String {
    format!(
        "\
{prog} — Inspect and drive the live AgentsTerm Android app from the VM.

HOW IT WORKS
  agent -> {prog} -> daemon (/api/app/*) -> WebSocket -> AgentsTerm Android app

PREREQUISITES (ON THE PHONE)
  1. The phone is connected to this VM's AgentsTerm daemon.
  2. Read-only inspection commands require:
       Settings > Debug sharing > Share debug logs to VM
       Settings > Debug sharing > Allow VM agents to inspect the app
     (Logcat and screenshots also follow Include Android logcat / Include screenshot.)
  3. UI control commands (tap, long-press, swipe, scroll, type, key) also require:
       Settings > Debug sharing > Allow VM agents to control the app
  4. Screen recording (record) also requires:
       Settings > Debug sharing > Allow VM agents to record the screen
     and the user approves every recording in an Android dialog.
  5. Screenshots, `ui`, and control commands need the app in the foreground (the user sees
     a brief toast on the phone). Only drive the app when the task calls for it.

RECOMMENDED AGENT WORKFLOW
  1. Always run `{prog} status` first.
     - Exit code 3 means disconnected or permission is off; ask the user to enable it
       rather than retrying in a loop. Check `controlReady` before sending UI actions.
  2. Look before acting:
       {prog} ui --brief
       {prog} screenshot
     Screenshots default to ~/.agents-term/tmp/ (owner-only 0600); pass `-o PATH` to override.
     All coordinates are in screenshot pixels (shared by `screenshot`, `ui`, `tap`, `swipe`).
     `ui --brief` prints each element's `[x,y]` center, role, text/value/description, `tag=...`,
     and interactive flags.
  3. Drive the app cleanly:
     - Prefer `--tag` (most stable), then `--text`, then screenshot pixel `X Y` coordinates.
     - Pass `-s ~/.agents-term/tmp/after.png` on any action to capture the screen right after it settles.
     - Use `wait --tag ...` or `wait --text ...` (and `--gone`) instead of sleeping.
     - `ui` only lists what is currently on screen; use `scroll` then `ui` to reach off-screen items.
  4. Verify & collect evidence:
     - Check `state`, `logs --category error`, `logcat --raw`, `crash --raw`.
     - Capture a full sanitized bundle with `{prog} dump --note \"context\"`
       (saved to ~/.agents-term/debug-dumps/latest/).

USAGE
  {prog} [GLOBAL FLAGS] <COMMAND> [COMMAND OPTIONS]
  {prog} <COMMAND> --help
  {prog} help [COMMAND]

GLOBAL FLAGS (accepted before or after COMMAND)
  --host HOST        Daemon host (default: config.json / AGENTS_TERM_HOST / 127.0.0.1)
  --port PORT        Daemon port (default: config.json / AGENTS_TERM_PORT / 7501)
  --token-stdin      Read bearer token from stdin (safe on shared hosts)
  --token TOKEN      Bearer token (discouraged: visible in ps/argv on shared hosts;
                     prefer config.json, AGENTSTERM_TOKEN / AGENTS_TERM_TOKEN, or --token-stdin)
  --config PATH      Daemon config JSON path (default: ~/.agents-term/config.json)
  --timeout SEC      Seconds to wait for the app to answer (default: 15)
  --pretty           Pretty-print JSON output

INSPECTION COMMANDS (read-only; need remote inspection opt-in)
  status             Check connection, inspection (`ready`), and control (`controlReady`)
  ping               Round-trip ping to the connected app
  state              Dump current screen, connection, tabs, recent messages, and settings
  logs               Query in-memory debug events (--limit, --category, --since, --grep, -f)
  logcat             Fetch app process Android logcat (--lines N, --raw)
  crash              Fetch last saved uncaught-exception stack trace (--raw)
  screenshot         Capture app window PNG (-o PATH)
  artifact-preview   Render an HTML artifact in the phone's WebView, off screen, to a PNG
  ui                 List on-screen UI elements (--brief, --interactive, --tag, --text, --exact)
  wait               Poll `ui` until a matching element appears or disappears (--gone)
  dump               Upload full debug bundle to ~/.agents-term/debug-dumps/latest/
  record             Record a video of the screen: `record start`, then `record stop -o PATH`
  raw                Send an arbitrary command name with a JSON object of args

UI CONTROL COMMANDS (need remote control opt-in; all accept -s/--screenshot and --settle)
  tap                Tap `X Y` (or `--xy X Y`) or `--tag` / `--text`
  long-press         Press and hold `X Y` (or `--xy X Y`) or `--tag` / `--text` (--duration-ms)
  swipe              Drag `X1 Y1 X2 Y2` (--duration-ms, --hold-ms)
  scroll             Scroll `up|down|left|right` without fling (--amount, --tag/--text)
  type               Type `TEXT` into focused field or `--tag` / `--field` (--replace, --submit)
  key                Press `back` or `enter`

EXAMPLES
  {prog} status
  {prog} ui --brief
  {prog} tap --tag send_button -s ~/.agents-term/tmp/after-send.png
  {prog} tap 980 2200
  {prog} long-press --text \"Summarize\" --duration-ms 1000
  {prog} type \"hello\" --tag composer_input --replace --submit
  {prog} scroll down --amount 0.5
  {prog} swipe 100 1200 900 1200 --hold-ms 150
  {prog} key back
  {prog} wait --tag menu_app_settings --gone --wait-timeout 5
  {prog} logs --category error --category ws --limit 50
  {prog} dump --note \"repro context\"
  {prog} record start --max-duration 120 --fps 15
  {prog} record stop

OUTPUT & EXIT CODES
  Stdout is JSON (unless `--raw` or `--brief`).
  Errors are printed to stderr as `{{\"ok\":false,\"code\":\"...\",\"error\":\"...\"}}`.
    0  Success
    1  Usage or local config error (`bad_args`, `bad_config`)
    2  Daemon unreachable, unauthorized, or too old (`daemon_unreachable`, `unauthorized`, `daemon_unsupported`)
    3  App not ready (`no_app_connected`, `unsupported_app`, `inspection_disabled`, `control_disabled`,
       `recording_disabled`, `app_disconnected`)
    4  App failed, timed out, or `wait` timed out (`app_error`, `timeout`, `wait_timeout`)
"
    )
}

pub(super) fn subcommand_help(prog: &str, cmd: &str) -> Option<String> {
    let text = match cmd {
        "status" => format!(
            "Usage: {prog} status\n\n\
             Show whether an AgentsTerm app is connected and ready for inspection (`ready`) and UI\n\
             control (`controlReady`). Exits 0 if `ready` is true, or 3 otherwise.\n"
        ),
        "ping" => format!(
            "Usage: {prog} ping\n\n\
             Round-trip a ping to the connected Android app.\n"
        ),
        "state" => format!(
            "Usage: {prog} state\n\n\
             Dump sanitized app state: connection status, current screen, tabs, recent messages, and settings.\n"
        ),
        "logs" => format!(
            "Usage: {prog} logs [--limit N] [--category CAT]... [--since MS] [--grep TEXT] [-f|--follow] [--interval SEC]\n\n\
             Fetch the app's in-memory debug event log (categories: http, ws, ssh, ui, lifecycle, error, app_state).\n\n\
             Options:\n\
               --limit N          Max events to return (default: 100, max: 600)\n\
               --category CAT     Filter to category (repeatable)\n\
               --since MS         Only events with ts >= epoch milliseconds\n\
               --grep TEXT        Case-insensitive substring filter on event/detail/payload\n\
               -f, --follow       Poll continuously and print one JSON event per line\n\
               --interval SEC     Poll interval for --follow in seconds (default: 2.0)\n"
        ),
        "logcat" => format!(
            "Usage: {prog} logcat [--lines N] [--raw]\n\n\
             Fetch Android logcat lines for the AgentsTerm app process.\n\n\
             Options:\n\
               --lines N          Lines to fetch (default: 400, max: 2000)\n\
               --raw              Print plain text instead of JSON\n"
        ),
        "crash" => format!(
            "Usage: {prog} crash [--raw]\n\n\
             Fetch the last uncaught-exception crash report saved by the app, if any.\n\n\
             Options:\n\
               --raw              Print plain text instead of JSON\n"
        ),
        "screenshot" => format!(
            "Usage: {prog} screenshot [-o|--output PATH]\n\n\
             Capture the foreground app window (including open dialogs and menus) to a PNG file.\n\
             Replaces `pngBase64` in the JSON output with `path` and `bytes`.\n\n\
             Options:\n\
               -o, --output PATH  Output PNG path (default: ~/.agents-term/tmp/agentsterm-screenshot-<timestamp>-<pid>.png)\n"
        ),
        "artifact-preview" => format!(
            "Usage: {prog} artifact-preview (--file PATH | --stdin | ARTIFACT_ID) [-o PATH] [--wait-ms N]\n\n\
             Render an HTML artifact in the phone's own WebView, off screen, and save a PNG of it.\n\
             The page gets the same sandbox and size as the in-app artifact viewer, so the PNG shows\n\
             what the user will see when they open it. Nothing appears on the phone.\n\
             Also available as `agentsterm-daemon artifact preview`.\n\n\
             The JSON output has `path`, `widthPx`/`heightPx`, `pageLoaded`, the `viewport` the page\n\
             saw in CSS pixels (`scrollHeight` above `height` means it scrolls), and `console`:\n\
             the page's console output and uncaught script errors.\n\n\
             Options:\n\
               -f, --file PATH    HTML file to preview (it does not have to be registered)\n\
               --stdin            Read the HTML from stdin\n\
               ARTIFACT_ID        Preview an artifact already registered on the tab\n\
               --tab TAB          Tab of ARTIFACT_ID (default: $AGENTSTERM_TAB_ID)\n\
               --wait-ms N        Time to let the page run after it loads (default 1500, max 10000)\n\
               -o, --output PATH  Output PNG path (default: ~/.agents-term/tmp/agentsterm-artifact-preview-<timestamp>-<pid>.png)\n"
        ),
        "record" => format!(
            "Usage: {prog} record start [--max-duration SEC] [--fps N]\n\
             \x20      {prog} record stop [-o|--output PATH] [--no-fetch]\n\
             \x20      {prog} record status\n\n\
             Record a video of the phone screen (MP4, no audio), for example as evidence of a test.\n\
             Needs Settings > Debug sharing > Allow VM agents to record the screen, and the app in the\n\
             foreground when it starts.\n\n\
             `start` makes Android ask the user to approve the recording, and returns once it is\n\
             running (it waits up to 75 seconds for the user). The video shows the whole screen,\n\
             keyboard and system bars included, in the same pixel space as `screenshot`.\n\
             `stop` ends it and downloads the video to this machine. A recording that ended by itself\n\
             (time limit reached, or stopped by the user) is downloaded the same way.\n\
             `status` reports `idle`, `recording` or `finished`.\n\n\
             Options:\n\
               --max-duration SEC  Stop by itself after SEC seconds (default: 60, at most 600)\n\
               --fps N             Target frame rate, 1 to 60 (default: 30)\n\
               -o, --output PATH   Output MP4 path (default: ~/.agents-term/tmp/agentsterm-recording-<timestamp>-<pid>.mp4)\n\
               --no-fetch          Stop without downloading the video\n"
        ),
        "dump" => format!(
            "Usage: {prog} dump [--note TEXT] [--no-screenshot]\n\n\
             Ask the app to upload a full sanitized debug bundle to ~/.agents-term/debug-dumps/latest/.\n\
             Automatically waits at least 60 seconds.\n\n\
             Options:\n\
               --note TEXT        Note included in summary.md\n\
               --no-screenshot    Skip capturing a screenshot in the bundle\n"
        ),
        "ui" => format!(
            "Usage: {prog} ui [--brief] [--interactive] [--tag TAG] [--text TEXT] [--exact]\n\n\
             List elements currently visible on screen with screenshot-pixel bounds, center `[x,y]`,\n\
             test tags, roles, text/value/description, and interactive flags.\n\n\
             Options:\n\
               --brief            Print one readable line per element instead of JSON\n\
               --interactive      Only clickable, longClickable, scrollable, or editable elements\n\
               --tag TAG          Filter by exact Compose testTag\n\
               --text TEXT        Filter by text, value, or description (case-insensitive substring)\n\
               --exact            Require --text to match exactly\n"
        ),
        "wait" => format!(
            "Usage: {prog} wait (--tag TAG | --text TEXT) [--exact] [--gone] [--wait-timeout SEC] [--interval SEC]\n\n\
             Poll `ui` until a matching element appears (or disappears with --gone). Exits 4 (`wait_timeout`) on timeout.\n\n\
             Options:\n\
               --tag TAG          Element with exact testTag\n\
               --text TEXT        Element whose text/value/description matches\n\
               --exact            Require --text to match exactly\n\
               --gone             Wait until no element matches\n\
               --wait-timeout SEC Seconds to keep polling (default: 10)\n\
               --interval SEC     Seconds between polls (default: 0.4, min: 0.05)\n"
        ),
        "tap" => format!(
            "Usage: {prog} tap (X Y | --xy X Y | --tag TAG | --text TEXT) [--exact] [--index N] [-s|--screenshot PNG] [--settle SEC]\n\n\
             Tap a screenshot-pixel coordinate or UI element. Requires 'Allow VM agents to control the app'.\n\n\
             Options:\n\
               X Y / --xy X Y     Tap position in screenshot pixels\n\
               --tag TAG          Element with exact testTag\n\
               --text TEXT        Element whose text/value/description matches\n\
               --exact            Require --text to match exactly\n\
               --index N          Pick N-th match when several match (default: 0)\n\
               -s, --screenshot   Capture a PNG after the action and include its path in JSON\n\
               --settle SEC       Seconds to wait before --screenshot (default: 0.6)\n"
        ),
        "long-press" => format!(
            "Usage: {prog} long-press (X Y | --xy X Y | --tag TAG | --text TEXT) [--exact] [--index N] [--duration-ms MS] [-s|--screenshot PNG] [--settle SEC]\n\n\
             Press and hold a screenshot-pixel coordinate or UI element. Requires 'Allow VM agents to control the app'.\n\n\
             Options:\n\
               X Y / --xy X Y     Position in screenshot pixels\n\
               --tag TAG          Element with exact testTag\n\
               --text TEXT        Element whose text/value/description matches\n\
               --exact            Require --text to match exactly\n\
               --index N          Pick N-th match when several match (default: 0)\n\
               --duration-ms MS   Hold duration in ms (default: 800; alias: --duration)\n\
               -s, --screenshot   Capture a PNG after the action\n\
               --settle SEC       Seconds to wait before --screenshot (default: 0.6)\n"
        ),
        "swipe" => format!(
            "Usage: {prog} swipe X1 Y1 X2 Y2 [--duration-ms MS] [--hold-ms MS] [-s|--screenshot PNG] [--settle SEC]\n\n\
             Drag a finger from (X1, Y1) to (X2, Y2) in screenshot pixels. Requires 'Allow VM agents to control the app'.\n\n\
             Options:\n\
               --duration-ms MS   Travel time in ms; shorter flings further (default: 300; alias: --duration)\n\
               --hold-ms MS       Rest at end before lifting to prevent fling (default: 0)\n\
               -s, --screenshot   Capture a PNG after the action\n\
               --settle SEC       Seconds to wait before --screenshot (default: 0.6)\n"
        ),
        "scroll" => format!(
            "Usage: {prog} scroll [up|down|left|right] [--amount FRAC] [--tag TAG] [--text TEXT] [--exact] [--index N] [-s|--screenshot PNG] [--settle SEC]\n\n\
             Scroll a list by dragging it without a fling. Direction names the content to reveal (default: down).\n\
             Requires 'Allow VM agents to control the app'.\n\n\
             Options:\n\
               up|down|left|right Content direction to reveal (default: down; also --direction DIR)\n\
               --amount FRAC      Fraction of container size to scroll (0.05..0.9, default: 0.6)\n\
               --tag / --text     Select a specific scrollable container (default: largest in top window)\n\
               --exact / --index  Refine selector matching\n\
               -s, --screenshot   Capture a PNG after the action\n\
               --settle SEC       Seconds to wait before --screenshot (default: 0.6)\n"
        ),
        "type" => format!(
            "Usage: {prog} type TEXT [--tag TAG] [--field LABEL] [--exact] [--index N] [--replace] [--submit] [-s|--screenshot PNG] [--settle SEC]\n\n\
             Enter TEXT in the focused text field or the field named by --tag / --field.\n\
             Requires 'Allow VM agents to control the app'.\n\n\
             Options:\n\
               TEXT               Text to enter (use `--` before text starting with `-`)\n\
               --tag TAG          Text field with exact testTag\n\
               --field LABEL      Text field whose label, text, or description contains LABEL\n\
               --exact            Require --field to match exactly\n\
               --index N          Pick N-th matching field (default: 0)\n\
               --replace          Replace existing content instead of inserting at cursor (alias: --clear)\n\
               --submit           Run the field's keyboard action (Send, Done, Search...)\n\
               -s, --screenshot   Capture a PNG after the action\n\
               --settle SEC       Seconds to wait before --screenshot (default: 0.6)\n"
        ),
        "key" => format!(
            "Usage: {prog} key (back|enter) [-s|--screenshot PNG] [--settle SEC]\n\n\
             Press Back (closes keyboard/menu/dialog or navigates back) or Enter (runs focused field's IME action).\n\
             Requires 'Allow VM agents to control the app'.\n\n\
             Options:\n\
               -s, --screenshot   Capture a PNG after the action\n\
               --settle SEC       Seconds to wait before --screenshot (default: 0.6)\n"
        ),
        "raw" => format!(
            "Usage: {prog} raw COMMAND [--args JSON_OBJECT | JSON_OBJECT]\n\n\
             Send an arbitrary command name and optional JSON object of arguments to the app.\n\n\
             Examples:\n\
               {prog} raw ping --args '{{}}'\n\
               {prog} raw state\n"
        ),
        _ => return None,
    };
    Some(text)
}
