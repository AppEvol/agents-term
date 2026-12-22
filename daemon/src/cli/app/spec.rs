//! Declarative table of the phone CLI's commands and flags, used for dispatch and help text.
//! Add or change a command here first; handlers are in `inspect.rs`, `control.rs` and
//! `capture.rs`.

use std::fmt::Write as _;

use super::args::CommandCtx;
use super::capture::{cmd_artifact_preview, cmd_record, cmd_screenshot};
use super::client::CliErr;
use super::control::{cmd_key, cmd_long_press, cmd_scroll, cmd_swipe, cmd_tap, cmd_type, cmd_wait};
use super::inspect::{
    cmd_crash, cmd_dump, cmd_logcat, cmd_logs, cmd_ping, cmd_raw, cmd_state, cmd_status, cmd_ui,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum CommandGroup {
    Inspection,
    Control,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum FlagKind {
    /// Boolean switch taking no value (e.g. `--pretty`, `-f`/`--follow`).
    Bool,
    /// Single value option with metavar (e.g. `--tag TAG`).
    Value(&'static str),
    /// Repeatable value option with metavar (e.g. `--category CAT`).
    MultiValue(&'static str),
    /// Two-token value option with two metavars (e.g. `--xy X Y`).
    Pair(&'static str, &'static str),
}

#[derive(Clone, Copy, Debug)]
pub(super) struct FlagSpec {
    pub(super) long: &'static str,
    pub(super) short: Option<&'static str>,
    pub(super) alias: Option<&'static str>,
    pub(super) kind: FlagKind,
    pub(super) help: &'static str,
}

impl FlagSpec {
    pub(super) const fn bool_flag(
        long: &'static str,
        short: Option<&'static str>,
        help: &'static str,
    ) -> Self {
        Self {
            long,
            short,
            alias: None,
            kind: FlagKind::Bool,
            help,
        }
    }

    pub(super) const fn value_flag(
        long: &'static str,
        short: Option<&'static str>,
        metavar: &'static str,
        help: &'static str,
    ) -> Self {
        Self {
            long,
            short,
            alias: None,
            kind: FlagKind::Value(metavar),
            help,
        }
    }

    pub(super) const fn multi_value_flag(
        long: &'static str,
        short: Option<&'static str>,
        metavar: &'static str,
        help: &'static str,
    ) -> Self {
        Self {
            long,
            short,
            alias: None,
            kind: FlagKind::MultiValue(metavar),
            help,
        }
    }

    pub(super) const fn pair_flag(
        long: &'static str,
        first: &'static str,
        second: &'static str,
        help: &'static str,
    ) -> Self {
        Self {
            long,
            short: None,
            alias: None,
            kind: FlagKind::Pair(first, second),
            help,
        }
    }

    pub(super) const fn with_alias(mut self, alias: &'static str) -> Self {
        self.alias = Some(alias);
        self
    }

    pub(super) fn matches(&self, token: &str) -> bool {
        token == self.long
            || self.short.is_some_and(|s| s == token)
            || self.alias.is_some_and(|a| a == token)
    }

    pub(super) fn display_label(&self) -> String {
        let mut label = match self.short {
            Some(short) => format!("{short}, {}", self.long),
            None => self.long.to_string(),
        };
        match self.kind {
            FlagKind::Bool => {}
            FlagKind::Value(meta) | FlagKind::MultiValue(meta) => {
                label.push(' ');
                label.push_str(meta);
            }
            FlagKind::Pair(a, b) => {
                label.push(' ');
                label.push_str(a);
                label.push(' ');
                label.push_str(b);
            }
        }
        label
    }

    pub(super) fn display_help(&self) -> String {
        match self.alias {
            Some(alias) => format!("{} (alias: {alias})", self.help),
            None => self.help.to_string(),
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub(super) struct PositionalDoc {
    pub(super) label: &'static str,
    pub(super) help: &'static str,
}

#[derive(Clone, Copy, Debug)]
pub(super) struct SubActionSpec {
    pub(super) name: &'static str,
    pub(super) usage_tail: &'static str,
    pub(super) flags: &'static [FlagSpec],
}

pub(super) type CommandHandler =
    fn(&CommandCtx<'_>, &'static CommandSpec, &[String]) -> Result<i32, CliErr>;

pub(super) struct CommandSpec {
    pub(super) name: &'static str,
    pub(super) group: CommandGroup,
    pub(super) summary: &'static str,
    pub(super) usage_tail: &'static str,
    pub(super) description: &'static str,
    pub(super) positionals: &'static [PositionalDoc],
    pub(super) flags: &'static [FlagSpec],
    pub(super) subactions: &'static [SubActionSpec],
    pub(super) examples: &'static [&'static str],
    pub(super) handler: CommandHandler,
}

pub(super) const GLOBAL_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--host",
        None,
        "HOST",
        "Daemon host (default: config.json / AGENTS_TERM_HOST / 127.0.0.1)",
    ),
    FlagSpec::value_flag(
        "--port",
        None,
        "PORT",
        "Daemon port (default: config.json / AGENTS_TERM_PORT / 7501)",
    ),
    FlagSpec::bool_flag(
        "--token-stdin",
        None,
        "Read bearer token from stdin (safe on shared hosts)",
    ),
    FlagSpec::value_flag(
        "--token",
        None,
        "TOKEN",
        "Bearer token (discouraged: visible in ps/argv on shared hosts;\nprefer config.json, AGENTSTERM_TOKEN / AGENTS_TERM_TOKEN, or --token-stdin)",
    ),
    FlagSpec::value_flag(
        "--config",
        None,
        "PATH",
        "Daemon config JSON path (default: ~/.agents-term/config.json)",
    ),
    FlagSpec::value_flag(
        "--timeout",
        None,
        "SEC",
        "Seconds to wait for the app to answer (default: 15)",
    ),
    FlagSpec::bool_flag("--pretty", None, "Pretty-print JSON output"),
];

// Reusable flag definitions shared across commands.
const FLAG_ID: FlagSpec = FlagSpec::value_flag(
    "--id",
    None,
    "N",
    "Element by stable node ID from `ui --brief` (accepts N or @N)",
);
const FLAG_TAG: FlagSpec =
    FlagSpec::value_flag("--tag", None, "TAG", "Element with exact Compose testTag");
const FLAG_TEXT: FlagSpec = FlagSpec::value_flag(
    "--text",
    None,
    "TEXT",
    "Element whose text, value, or description matches (case-insensitive substring)",
);
const FLAG_EXACT: FlagSpec =
    FlagSpec::bool_flag("--exact", None, "Require --text to match exactly");
const FLAG_INDEX: FlagSpec = FlagSpec::value_flag(
    "--index",
    None,
    "N",
    "Pick N-th match when several match (default: 0)",
);
const FLAG_WITHIN: FlagSpec = FlagSpec::value_flag(
    "--within",
    None,
    "TAG",
    "Scope search to descendants of element with testTag TAG",
);
const FLAG_WITHIN_ID: FlagSpec = FlagSpec::value_flag(
    "--within-id",
    None,
    "N",
    "Scope search to descendants of node ID N (accepts N or @N)",
);
const FLAG_ALL_WINDOWS: FlagSpec = FlagSpec::bool_flag(
    "--all-windows",
    None,
    "Include obscured background windows behind active modals",
);
const FLAG_XY: FlagSpec = FlagSpec::pair_flag(
    "--xy",
    "X",
    "Y",
    "Target position in screenshot pixels (alternative to positional X Y)",
);
const FLAG_UI_AFTER: FlagSpec = FlagSpec::bool_flag(
    "--ui",
    None,
    "Return settled post-action UI tree in the same call",
);
const FLAG_UI_DIFF: FlagSpec = FlagSpec::bool_flag(
    "--ui-diff",
    None,
    "Return structural diff of UI changes after the action settles",
);
const FLAG_BRIEF_AFTER: FlagSpec = FlagSpec::bool_flag(
    "--brief",
    None,
    "Render returned --ui or --ui-diff as compact text instead of JSON",
)
.with_alias("--tree");
const FLAG_SCREENSHOT: FlagSpec = FlagSpec::value_flag(
    "--screenshot",
    Some("-s"),
    "PNG",
    "Capture a PNG after the action and include its path in JSON (for visual checks)",
);
const FLAG_SETTLE: FlagSpec = FlagSpec::value_flag(
    "--settle",
    None,
    "SEC",
    "Seconds to wait before --ui, --ui-diff, or --screenshot (default: 0.6)",
);

const LOGS_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--limit",
        None,
        "N",
        "Max events to return (default: 100, max: 600)",
    ),
    FlagSpec::multi_value_flag("--category", None, "CAT", "Filter to category (repeatable)"),
    FlagSpec::value_flag(
        "--since",
        None,
        "MS",
        "Only events with ts >= epoch milliseconds",
    ),
    FlagSpec::value_flag(
        "--grep",
        None,
        "TEXT",
        "Case-insensitive substring filter on event/detail/payload",
    ),
    FlagSpec::bool_flag(
        "--follow",
        Some("-f"),
        "Poll continuously and print one JSON event per line",
    ),
    FlagSpec::value_flag(
        "--interval",
        None,
        "SEC",
        "Poll interval for --follow in seconds (default: 2.0)",
    ),
];

const LOGCAT_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--lines",
        None,
        "N",
        "Lines to fetch (default: 400, max: 2000)",
    ),
    FlagSpec::bool_flag("--raw", None, "Print plain text instead of JSON"),
];

const CRASH_FLAGS: &[FlagSpec] = &[FlagSpec::bool_flag(
    "--raw",
    None,
    "Print plain text instead of JSON",
)];

const SCREENSHOT_FLAGS: &[FlagSpec] = &[FlagSpec::value_flag(
    "--output",
    Some("-o"),
    "PATH",
    "Output PNG path (default: ~/.agents-term/tmp/agentsterm-screenshot-<timestamp>-<pid>.png)",
)];

const ARTIFACT_PREVIEW_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--file",
        Some("-f"),
        "PATH",
        "HTML file to preview (it does not have to be registered)",
    ),
    FlagSpec::bool_flag("--stdin", None, "Read the HTML from stdin"),
    FlagSpec::value_flag(
        "--artifact",
        None,
        "ID",
        "Preview an artifact already registered on the tab (also positional ARTIFACT_ID)",
    ),
    FlagSpec::value_flag(
        "--tab",
        None,
        "TAB",
        "Tab of ARTIFACT_ID (default: $AGENTSTERM_TAB_ID)",
    ),
    FlagSpec::value_flag(
        "--wait-ms",
        None,
        "N",
        "Time to let the page run after it loads (default 1500, max 10000)",
    ),
    FlagSpec::value_flag(
        "--output",
        Some("-o"),
        "PATH",
        "Output PNG path (default: ~/.agents-term/tmp/agentsterm-artifact-preview-<timestamp>-<pid>.png)",
    ),
];

const RECORD_START_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--max-duration",
        None,
        "SEC",
        "Stop by itself after SEC seconds (default: 60, at most 600)",
    ),
    FlagSpec::value_flag(
        "--fps",
        None,
        "N",
        "Target frame rate, 1 to 60 (default: 30)",
    ),
];

const RECORD_STOP_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--output",
        Some("-o"),
        "PATH",
        "Output MP4 path (default: ~/.agents-term/tmp/agentsterm-recording-<timestamp>-<pid>.mp4)",
    ),
    FlagSpec::bool_flag("--no-fetch", None, "Stop without downloading the video"),
];

const RECORD_SUBACTIONS: &[SubActionSpec] = &[
    SubActionSpec {
        name: "start",
        usage_tail: "[--max-duration SEC] [--fps N]",
        flags: RECORD_START_FLAGS,
    },
    SubActionSpec {
        name: "stop",
        usage_tail: "[-o|--output PATH] [--no-fetch]",
        flags: RECORD_STOP_FLAGS,
    },
    SubActionSpec {
        name: "status",
        usage_tail: "",
        flags: &[],
    },
];

const DUMP_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag("--note", None, "TEXT", "Note included in summary.md"),
    FlagSpec::bool_flag(
        "--no-screenshot",
        None,
        "Skip capturing a screenshot in the bundle",
    ),
];

const UI_FLAGS: &[FlagSpec] = &[
    FlagSpec::bool_flag(
        "--brief",
        None,
        "Print compact indented DOM-like UI tree instead of JSON",
    )
    .with_alias("--tree"),
    FlagSpec::bool_flag(
        "--bounds",
        None,
        "Include `[l,t..r,b]` bounds on each node in `--brief` output",
    ),
    FlagSpec::bool_flag(
        "--flat",
        None,
        "Return flat pre-order `nodes` list instead of nested `roots` tree",
    ),
    FlagSpec::bool_flag(
        "--interactive",
        None,
        "Only clickable, longClickable, scrollable, or editable elements",
    ),
    FLAG_ALL_WINDOWS,
    FlagSpec::bool_flag(
        "--unmerged",
        None,
        "Inspect unmerged Compose semantics tree",
    ),
    FlagSpec::bool_flag(
        "--include-hidden",
        None,
        "Include nodes marked invisible/hidden from accessibility",
    ),
    FlagSpec::value_flag(
        "--max-depth",
        None,
        "N",
        "Limit rendered/returned tree depth (0 = root level only)",
    ),
    FLAG_ID,
    FLAG_TAG,
    FLAG_TEXT,
    FLAG_EXACT,
    FLAG_INDEX,
    FLAG_WITHIN,
    FLAG_WITHIN_ID,
];

const WAIT_FLAGS: &[FlagSpec] = &[
    FLAG_ID,
    FLAG_TAG,
    FLAG_TEXT,
    FLAG_EXACT,
    FLAG_WITHIN,
    FLAG_WITHIN_ID,
    FLAG_ALL_WINDOWS,
    FlagSpec::bool_flag("--gone", None, "Wait until no element matches"),
    FlagSpec::value_flag(
        "--wait-timeout",
        None,
        "SEC",
        "Seconds to keep polling (default: 10)",
    ),
    FlagSpec::value_flag(
        "--interval",
        None,
        "SEC",
        "Seconds between polls (default: 0.4, min: 0.05)",
    ),
];

const TAP_FLAGS: &[FlagSpec] = &[
    FLAG_XY,
    FLAG_ID,
    FLAG_TAG,
    FLAG_TEXT,
    FLAG_EXACT,
    FLAG_INDEX,
    FLAG_WITHIN,
    FLAG_WITHIN_ID,
    FLAG_ALL_WINDOWS,
    FLAG_UI_AFTER,
    FLAG_UI_DIFF,
    FLAG_BRIEF_AFTER,
    FLAG_SCREENSHOT,
    FLAG_SETTLE,
];

const LONG_PRESS_FLAGS: &[FlagSpec] = &[
    FLAG_XY,
    FLAG_ID,
    FLAG_TAG,
    FLAG_TEXT,
    FLAG_EXACT,
    FLAG_INDEX,
    FLAG_WITHIN,
    FLAG_WITHIN_ID,
    FLAG_ALL_WINDOWS,
    FlagSpec::value_flag(
        "--duration-ms",
        None,
        "MS",
        "Hold duration in ms (default: 800)",
    )
    .with_alias("--duration"),
    FLAG_UI_AFTER,
    FLAG_UI_DIFF,
    FLAG_BRIEF_AFTER,
    FLAG_SCREENSHOT,
    FLAG_SETTLE,
];

const SWIPE_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--duration-ms",
        None,
        "MS",
        "Travel time in ms; shorter flings further (default: 300)",
    )
    .with_alias("--duration"),
    FlagSpec::value_flag(
        "--hold-ms",
        None,
        "MS",
        "Rest at end before lifting to prevent fling (default: 0)",
    ),
    FLAG_UI_AFTER,
    FLAG_UI_DIFF,
    FLAG_BRIEF_AFTER,
    FLAG_SCREENSHOT,
    FLAG_SETTLE,
];

const SCROLL_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--direction",
        None,
        "DIR",
        "Content direction to reveal: up, down, left, right (default: down)",
    ),
    FlagSpec::value_flag(
        "--amount",
        None,
        "FRAC",
        "Fraction of container size to scroll (0.05..0.9, default: 0.6)",
    ),
    FLAG_ID,
    FLAG_TAG,
    FLAG_TEXT,
    FLAG_EXACT,
    FLAG_INDEX,
    FLAG_WITHIN,
    FLAG_WITHIN_ID,
    FLAG_ALL_WINDOWS,
    FLAG_UI_AFTER,
    FLAG_UI_DIFF,
    FLAG_BRIEF_AFTER,
    FLAG_SCREENSHOT,
    FLAG_SETTLE,
];

const TYPE_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "--id",
        None,
        "N",
        "Text field by stable node ID from `ui --brief` (accepts N or @N)",
    ),
    FlagSpec::value_flag("--tag", None, "TAG", "Text field with exact testTag"),
    FlagSpec::value_flag(
        "--field",
        None,
        "LABEL",
        "Text field whose label, text, or description contains LABEL",
    ),
    FlagSpec::bool_flag("--exact", None, "Require --field to match exactly"),
    FlagSpec::value_flag(
        "--index",
        None,
        "N",
        "Pick N-th matching field (default: 0)",
    ),
    FLAG_WITHIN,
    FLAG_WITHIN_ID,
    FLAG_ALL_WINDOWS,
    FlagSpec::bool_flag(
        "--replace",
        None,
        "Replace existing content instead of inserting at cursor",
    )
    .with_alias("--clear"),
    FlagSpec::bool_flag(
        "--submit",
        None,
        "Run the field's keyboard action (Send, Done, Search...)",
    ),
    FLAG_UI_AFTER,
    FLAG_UI_DIFF,
    FLAG_BRIEF_AFTER,
    FLAG_SCREENSHOT,
    FLAG_SETTLE,
];

const KEY_FLAGS: &[FlagSpec] = &[
    FLAG_UI_AFTER,
    FLAG_UI_DIFF,
    FLAG_BRIEF_AFTER,
    FLAG_SCREENSHOT,
    FLAG_SETTLE,
];

const RAW_FLAGS: &[FlagSpec] = &[FlagSpec::value_flag(
    "--args",
    None,
    "JSON",
    "JSON object of command arguments (alternative to positional JSON_OBJECT)",
)];

pub(super) const COMMANDS: &[CommandSpec] = &[
    CommandSpec {
        name: "status",
        group: CommandGroup::Inspection,
        summary: "Check connection, inspection (`ready`), and control (`controlReady`)",
        usage_tail: "",
        description: "Show whether an AgentsTerm app is connected and ready for inspection (`ready`) and UI\n\
                      control (`controlReady`). Exits 0 if `ready` is true, or 3 otherwise.",
        positionals: &[],
        flags: &[],
        subactions: &[],
        examples: &[],
        handler: cmd_status,
    },
    CommandSpec {
        name: "ping",
        group: CommandGroup::Inspection,
        summary: "Round-trip ping to the connected app",
        usage_tail: "",
        description: "Round-trip a ping to the connected Android app.",
        positionals: &[],
        flags: &[],
        subactions: &[],
        examples: &[],
        handler: cmd_ping,
    },
    CommandSpec {
        name: "state",
        group: CommandGroup::Inspection,
        summary: "Dump current screen, connection, tabs, recent messages, and settings",
        usage_tail: "",
        description: "Dump sanitized app state: connection status, current screen, tabs, recent messages, and settings.",
        positionals: &[],
        flags: &[],
        subactions: &[],
        examples: &[],
        handler: cmd_state,
    },
    CommandSpec {
        name: "logs",
        group: CommandGroup::Inspection,
        summary: "Query in-memory debug events (--limit, --category, --since, --grep, -f)",
        usage_tail: "[--limit N] [--category CAT]... [--since MS] [--grep TEXT] [-f|--follow] [--interval SEC]",
        description: "Fetch the app's in-memory debug event log (categories: http, ws, ssh, ui, lifecycle, error, app_state).",
        positionals: &[],
        flags: LOGS_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_logs,
    },
    CommandSpec {
        name: "logcat",
        group: CommandGroup::Inspection,
        summary: "Fetch app process Android logcat (--lines N, --raw)",
        usage_tail: "[--lines N] [--raw]",
        description: "Fetch Android logcat lines for the AgentsTerm app process.",
        positionals: &[],
        flags: LOGCAT_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_logcat,
    },
    CommandSpec {
        name: "crash",
        group: CommandGroup::Inspection,
        summary: "Fetch last saved uncaught-exception stack trace (--raw)",
        usage_tail: "[--raw]",
        description: "Fetch the last uncaught-exception crash report saved by the app, if any.",
        positionals: &[],
        flags: CRASH_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_crash,
    },
    CommandSpec {
        name: "screenshot",
        group: CommandGroup::Inspection,
        summary: "Capture app window PNG (-o PATH) for visual/layout checks",
        usage_tail: "[-o|--output PATH]",
        description: "Capture the foreground app window (including open dialogs and menus) to a PNG file.\n\
                      Reserve screenshots for visual/layout checks — prefer `ui --brief` and `--ui-diff` for routine inspection.\n\
                      Replaces `pngBase64` in the JSON output with `path` and `bytes`.",
        positionals: &[],
        flags: SCREENSHOT_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_screenshot,
    },
    CommandSpec {
        name: "artifact-preview",
        group: CommandGroup::Inspection,
        summary: "Render an HTML artifact in the phone's WebView, off screen, to a PNG",
        usage_tail: "(--file PATH | --stdin | ARTIFACT_ID) [-o PATH] [--wait-ms N]",
        description: "Render an HTML artifact in the phone's own WebView, off screen, and save a PNG of it.\n\
                      The page gets the same sandbox and size as the in-app artifact viewer, so the PNG shows\n\
                      what the user will see when they open it. Nothing appears on the phone.\n\
                      Also available as `agentsterm-daemon artifact preview`.\n\n\
                      The JSON output has `path`, `widthPx`/`heightPx`, `pageLoaded`, the `viewport` the page\n\
                      saw in CSS pixels (`scrollHeight` above `height` means it scrolls), and `console`:\n\
                      the page's console output and uncaught script errors.",
        positionals: &[PositionalDoc {
            label: "ARTIFACT_ID",
            help: "Preview an artifact already registered on the tab",
        }],
        flags: ARTIFACT_PREVIEW_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_artifact_preview,
    },
    CommandSpec {
        name: "ui",
        group: CommandGroup::Inspection,
        summary: "Inspect hierarchical UI state tree (--brief/--tree, --bounds, --all-windows, --within)",
        usage_tail: "[--brief|--tree] [--bounds] [--flat] [--interactive] [--all-windows] [--unmerged] [--include-hidden] [--max-depth N] [--id N] [--tag TAG] [--text TEXT] [--exact] [--index N] [--within TAG] [--within-id N]",
        description: "Inspect the foreground app's hierarchical UI state tree (`roots`) with screen/modal/drawer/IME\n\
                      header metadata, stable `@id` node IDs, test tags, roles, scroll ranges, and interactive states.\n\
                      By default scopes to the active modal window when a modal overlay is open (pass `--all-windows` to include obscured windows).\n\
                      Use `--brief` (or `--tree`) for a compact indented tree.",
        positionals: &[],
        flags: UI_FLAGS,
        subactions: &[],
        examples: &[
            "ui --brief",
            "ui --tree --bounds",
            "ui --within tab_row_abc --brief",
            "ui --all-windows --brief",
        ],
        handler: cmd_ui,
    },
    CommandSpec {
        name: "wait",
        group: CommandGroup::Inspection,
        summary: "Poll `ui` until a matching element appears or disappears (--id/--tag/--text, --gone)",
        usage_tail: "(--id N | --tag TAG | --text TEXT) [--exact] [--within TAG] [--within-id N] [--all-windows] [--gone] [--wait-timeout SEC] [--interval SEC]",
        description: "Poll `ui` until a matching element appears (or disappears with --gone). Exits 4 (`wait_timeout`) on timeout.",
        positionals: &[],
        flags: WAIT_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_wait,
    },
    CommandSpec {
        name: "dump",
        group: CommandGroup::Inspection,
        summary: "Upload full debug bundle to ~/.agents-term/debug-dumps/latest/",
        usage_tail: "[--note TEXT] [--no-screenshot]",
        description: "Ask the app to upload a full sanitized debug bundle to ~/.agents-term/debug-dumps/latest/.\n\
                      Automatically waits at least 60 seconds.",
        positionals: &[],
        flags: DUMP_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_dump,
    },
    CommandSpec {
        name: "record",
        group: CommandGroup::Inspection,
        summary: "Record a video of the screen: `record start`, then `record stop -o PATH`",
        usage_tail: "",
        description: "Record a video of the phone screen (MP4, no audio), for example as evidence of a test.\n\
                      Needs Settings > Debug sharing > Allow VM agents to record the screen, and the app in the\n\
                      foreground when it starts.\n\n\
                      `start` makes Android ask the user to approve the recording, and returns once it is\n\
                      running (it waits up to 75 seconds for the user). The video shows the whole screen,\n\
                      keyboard and system bars included, in the same pixel space as `screenshot`.\n\
                      `stop` ends it and downloads the video to this machine. A recording that ended by itself\n\
                      (time limit reached, or stopped by the user) is downloaded the same way.\n\
                      `status` reports `idle`, `recording` or `finished`.",
        positionals: &[],
        flags: &[],
        subactions: RECORD_SUBACTIONS,
        examples: &[],
        handler: cmd_record,
    },
    CommandSpec {
        name: "raw",
        group: CommandGroup::Inspection,
        summary: "Send an arbitrary command name with a JSON object of args",
        usage_tail: "COMMAND [--args JSON_OBJECT | JSON_OBJECT]",
        description: "Send an arbitrary command name and optional JSON object of arguments to the app.",
        positionals: &[
            PositionalDoc {
                label: "COMMAND",
                help: "App command name to invoke",
            },
            PositionalDoc {
                label: "JSON_OBJECT",
                help: "Optional JSON object of arguments (alternative to --args)",
            },
        ],
        flags: RAW_FLAGS,
        subactions: &[],
        examples: &["raw ping --args '{}'", "raw state"],
        handler: cmd_raw,
    },
    CommandSpec {
        name: "tap",
        group: CommandGroup::Control,
        summary: "Tap `--id N`, `--tag`, `--text`, or `X Y` (supports --ui / --ui-diff)",
        usage_tail: "(X Y | --xy X Y | --id N | --tag TAG | --text TEXT) [--exact] [--index N] [--within TAG] [--within-id N] [--all-windows] [--ui|--ui-diff] [--brief|--tree] [-s|--screenshot PNG] [--settle SEC]",
        description: "Tap a UI element (`--id`, `--tag`, `--text`, optionally scoped with `--within`) or screenshot-pixel coordinate.\n\
                      Pass `--ui-diff --brief` or `--ui --brief` to verify the settled result without taking a screenshot.\n\
                      Requires 'Allow VM agents to control the app'.",
        positionals: &[PositionalDoc {
            label: "X Y",
            help: "Tap position in screenshot pixels",
        }],
        flags: TAP_FLAGS,
        subactions: &[],
        examples: &[
            "tap --tag agent_option_shell --ui-diff --brief",
            "tap --id @124 --ui-diff --brief",
            "tap --within tab_row_abc --text \"Close\" --ui-diff --brief",
        ],
        handler: cmd_tap,
    },
    CommandSpec {
        name: "long-press",
        group: CommandGroup::Control,
        summary: "Press and hold `--id N`, `--tag`, `--text`, or `X Y` (--duration-ms)",
        usage_tail: "(X Y | --xy X Y | --id N | --tag TAG | --text TEXT) [--exact] [--index N] [--within TAG] [--within-id N] [--all-windows] [--duration-ms MS] [--ui|--ui-diff] [--brief|--tree] [-s|--screenshot PNG] [--settle SEC]",
        description: "Press and hold a UI element or screenshot-pixel coordinate. Requires 'Allow VM agents to control the app'.",
        positionals: &[PositionalDoc {
            label: "X Y",
            help: "Position in screenshot pixels",
        }],
        flags: LONG_PRESS_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_long_press,
    },
    CommandSpec {
        name: "swipe",
        group: CommandGroup::Control,
        summary: "Drag `X1 Y1 X2 Y2` (--duration-ms, --hold-ms, --ui/--ui-diff)",
        usage_tail: "X1 Y1 X2 Y2 [--duration-ms MS] [--hold-ms MS] [--ui|--ui-diff] [--brief|--tree] [-s|--screenshot PNG] [--settle SEC]",
        description: "Drag a finger from (X1, Y1) to (X2, Y2) in screenshot pixels. Requires 'Allow VM agents to control the app'.",
        positionals: &[PositionalDoc {
            label: "X1 Y1 X2 Y2",
            help: "Start and end coordinates in screenshot pixels",
        }],
        flags: SWIPE_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_swipe,
    },
    CommandSpec {
        name: "scroll",
        group: CommandGroup::Control,
        summary: "Scroll `up|down|left|right` without fling (--amount, --id/--tag/--text)",
        usage_tail: "[up|down|left|right] [--amount FRAC] [--id N] [--tag TAG] [--text TEXT] [--exact] [--index N] [--within TAG] [--within-id N] [--all-windows] [--ui|--ui-diff] [--brief|--tree] [-s|--screenshot PNG] [--settle SEC]",
        description: "Scroll a list by dragging it without a fling. Direction names the content to reveal (default: down).\n\
                      Requires 'Allow VM agents to control the app'.",
        positionals: &[PositionalDoc {
            label: "up|down|left|right",
            help: "Content direction to reveal (default: down; also --direction DIR)",
        }],
        flags: SCROLL_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_scroll,
    },
    CommandSpec {
        name: "type",
        group: CommandGroup::Control,
        summary: "Type `TEXT` into focused field/PTY or `--id` / `--tag` / `--field` (--replace, --submit)",
        usage_tail: "TEXT [--id N] [--tag TAG] [--field LABEL] [--exact] [--index N] [--within TAG] [--within-id N] [--all-windows] [--replace] [--submit] [--ui|--ui-diff] [--brief|--tree] [-s|--screenshot PNG] [--settle SEC]",
        description: "Enter TEXT into the focused text field (including PTY terminal input) or the field named by `--id` / `--tag` / `--field`.\n\
                      Requires 'Allow VM agents to control the app'.",
        positionals: &[PositionalDoc {
            label: "TEXT",
            help: "Text to enter (use `--` before text starting with `-`)",
        }],
        flags: TYPE_FLAGS,
        subactions: &[],
        examples: &[],
        handler: cmd_type,
    },
    CommandSpec {
        name: "key",
        group: CommandGroup::Control,
        summary: "Press named key (`back`, `enter`, `tab`, `esc`, arrows...) or chord (`ctrl+c`, `shift+tab`)",
        usage_tail: "KEY [--ui|--ui-diff] [--brief|--tree] [-s|--screenshot PNG] [--settle SEC]",
        description: "Send a named key (`back`, `enter`, `tab`, `esc`, `backspace`, `delete`, `space`, `up`, `down`,\n\
                      `left`, `right`, `home`, `end`, `pgup`, `pgdn`) or modifier chord (`ctrl+<k>`, `alt+<k>`, `shift+<k>`).\n\
                      `back` dismisses the keyboard, modal sheet/dialog, or navigates back and reports the actual outcome.\n\
                      Requires 'Allow VM agents to control the app'.",
        positionals: &[PositionalDoc {
            label: "KEY",
            help: "Named key or modifier chord (e.g. back, enter, tab, esc, up, ctrl+c, alt+b, shift+tab)",
        }],
        flags: KEY_FLAGS,
        subactions: &[],
        examples: &["key back --ui-diff --brief", "key ctrl+c", "key shift+tab"],
        handler: cmd_key,
    },
];

pub(super) fn find_command(name: &str) -> Option<&'static CommandSpec> {
    COMMANDS.iter().find(|cmd| cmd.name == name)
}

pub(super) fn find_flag(flags: &'static [FlagSpec], token: &str) -> Option<&'static FlagSpec> {
    flags.iter().find(|flag| flag.matches(token))
}

fn write_aligned_rows(out: &mut String, rows: &[(String, String)], min_width: usize) {
    let width = rows
        .iter()
        .map(|(label, _)| label.len())
        .max()
        .unwrap_or(0)
        .max(min_width);
    let cont_indent = " ".repeat(width + 4);
    for (label, help) in rows {
        let mut lines = help.lines();
        let first = lines.next().unwrap_or("");
        let _ = writeln!(out, "  {label:<width$}  {first}");
        for line in lines {
            let _ = writeln!(out, "{cont_indent}{line}");
        }
    }
}

pub(super) fn main_help(prog: &str) -> String {
    let mut out = format!(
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
  5. Screenshots, `ui`, and control commands need the app in the foreground (screenshots show
     a brief toast on the phone). Prefer `ui --brief` and `--ui-diff` over repeated screenshots,
     and only drive the app when the task calls for it.

RECOMMENDED AGENT WORKFLOW (TREE-FIRST)
  1. Always run `{prog} status` first.
     - Exit code 3 means disconnected or permission is off; ask the user to enable it
       rather than retrying in a loop. Check `controlReady` before sending UI actions.
  2. Inspect the live UI tree (fast, zero screenshot toast):
       {prog} ui --brief
     `ui --brief` (alias `--tree`) renders an indented DOM-like tree with header metadata
     (screen, active modal, drawer, tab, connection, IME), stable `@<id>` node refs, `#tag`,
     scroll ranges, and selected/toggle/enabled/focused states. When a modal is open, only the
     active modal window is shown by default (pass `--all-windows` to inspect obscured windows).
     Reserve `{prog} screenshot` (saved to ~/.agents-term/tmp/, 0600) for visual/layout checks.
  3. Drive the app and verify structurally in one round-trip:
     - Prefer `--tag` or `--id @N` (from `ui --brief`), then `--within TAG --text ...`, then `X Y`.
     - Pass `--ui-diff --brief` (or `--ui --brief`) on any control action to see the settled
       structural changes in the same RPC without taking a screenshot.
     - Use `wait --tag ...` / `wait --id ...` / `wait --text ...` (and `--gone`) instead of sleeping.
     - Check `scrollY=... (can-scroll-down)` in `ui --brief` to see when off-screen content exists;
       use `scroll` with `--ui --brief` to step through long lists.
  4. Verify & collect evidence:
     - Check `state`, `logs --category error`, `logcat --raw`, `crash --raw`.
     - Take a `screenshot` only when checking visual styling/layout or capturing a bug repro.
     - Capture a full sanitized bundle with `{prog} dump --note \"context\"`
       (saved to ~/.agents-term/debug-dumps/latest/).

USAGE
  {prog} [GLOBAL FLAGS] <COMMAND> [COMMAND OPTIONS]
  {prog} <COMMAND> --help
  {prog} help [COMMAND]

GLOBAL FLAGS (accepted before or after COMMAND)
"
    );

    let global_rows: Vec<(String, String)> = GLOBAL_FLAGS
        .iter()
        .map(|f| (f.display_label(), f.display_help()))
        .collect();
    write_aligned_rows(&mut out, &global_rows, 17);

    out.push_str("\nINSPECTION COMMANDS (read-only; need remote inspection opt-in)\n");
    let inspection_rows: Vec<(String, String)> = COMMANDS
        .iter()
        .filter(|c| c.group == CommandGroup::Inspection)
        .map(|c| (c.name.to_string(), c.summary.to_string()))
        .collect();
    write_aligned_rows(&mut out, &inspection_rows, 17);

    out.push_str(
        "\nUI CONTROL COMMANDS (need remote control opt-in; all accept --ui, --ui-diff, --brief/--tree, -s/--screenshot, --settle)\n",
    );
    let control_rows: Vec<(String, String)> = COMMANDS
        .iter()
        .filter(|c| c.group == CommandGroup::Control)
        .map(|c| (c.name.to_string(), c.summary.to_string()))
        .collect();
    write_aligned_rows(&mut out, &control_rows, 17);

    let _ = write!(
        out,
        "\nEXAMPLES
  {prog} status
  {prog} ui --brief
  {prog} ui --tree --bounds --all-windows
  {prog} tap --tag agent_option_shell --ui-diff --brief
  {prog} tap --id @124 --ui-diff --brief
  {prog} tap --within tab_row_abc --text \"Close\" --ui-diff --brief
  {prog} long-press --text \"Summarize\" --duration-ms 1000 --ui --brief
  {prog} type \"hello\" --tag composer_input --replace --submit --ui-diff --brief
  {prog} scroll down --amount 0.5 --ui --brief
  {prog} swipe 100 1200 900 1200 --hold-ms 150 --ui-diff --brief
  {prog} key back --ui-diff --brief
  {prog} key ctrl+c
  {prog} wait --tag menu_app_settings --gone --wait-timeout 5
  {prog} logs --category error --category ws --limit 50
  {prog} screenshot -o ~/.agents-term/tmp/visual-check.png
  {prog} dump --note \"repro context\"
  {prog} record start --max-duration 120 --fps 15
  {prog} record stop

OUTPUT & EXIT CODES
  Stdout is JSON (unless `--raw`, `--brief`, or `--tree`).
  Errors are printed to stderr as `{{\"ok\":false,\"code\":\"...\",\"error\":\"...\"}}`.
    0  Success
    1  Usage or local config error (`bad_args`, `bad_config`)
    2  Daemon unreachable, unauthorized, or too old (`daemon_unreachable`, `unauthorized`, `daemon_unsupported`)
    3  App not ready (`no_app_connected`, `unsupported_app`, `inspection_disabled`, `control_disabled`,
       `recording_disabled`, `app_disconnected`)
    4  App failed, timed out, or `wait` timed out (`app_error`, `timeout`, `wait_timeout`)
"
    );

    out
}

pub(super) fn subcommand_help_as(
    prog: &str,
    cmd: &str,
    display_name: Option<&str>,
) -> Option<String> {
    let spec = find_command(cmd)?;
    let shown_name = display_name.unwrap_or(spec.name);
    let mut out = String::new();

    if spec.subactions.is_empty() {
        if spec.usage_tail.is_empty() {
            let _ = writeln!(out, "Usage: {prog} {shown_name}");
        } else {
            let _ = writeln!(out, "Usage: {prog} {shown_name} {}", spec.usage_tail);
        }
    } else {
        for (idx, action) in spec.subactions.iter().enumerate() {
            let prefix = if idx == 0 { "Usage: " } else { "       " };
            if action.usage_tail.is_empty() {
                let _ = writeln!(out, "{prefix}{prog} {shown_name} {}", action.name);
            } else {
                let _ = writeln!(
                    out,
                    "{prefix}{prog} {shown_name} {} {}",
                    action.name, action.usage_tail
                );
            }
        }
    }

    let _ = writeln!(out, "\n{}", spec.description);

    let mut option_rows: Vec<(String, String)> = Vec::new();
    for pos in spec.positionals {
        option_rows.push((pos.label.to_string(), pos.help.to_string()));
    }
    for flag in spec.flags {
        option_rows.push((flag.display_label(), flag.display_help()));
    }
    for action in spec.subactions {
        for flag in action.flags {
            option_rows.push((flag.display_label(), flag.display_help()));
        }
    }
    if !option_rows.is_empty() {
        out.push_str("\nOptions:\n");
        write_aligned_rows(&mut out, &option_rows, 17);
    }

    if !spec.examples.is_empty() {
        out.push_str("\nExamples:\n");
        for example in spec.examples {
            let _ = writeln!(out, "  {prog} {example}");
        }
    }

    Some(out)
}
