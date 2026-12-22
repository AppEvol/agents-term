//! `agents_term_app_cli` (also `agentsterm-daemon app`): inspects and drives the connected phone
//! through the running daemon. Commands are declared in `spec`; the daemon side is
//! `crate::phone_bridge`.

mod args;
mod capture;
mod client;
mod control;
mod format;
mod inspect;
mod spec;

#[cfg(feature = "bench-support")]
pub(crate) use format::{
    collect_tree_nodes, format_ui_brief_with_options, format_ui_diff, UiFormatOptions,
};

use serde_json::{json, Map, Value};
use std::io;

use args::{wants_subcommand_help, CommandCtx, GlobalOpts};
use client::{load_connection, read_token_from_reader, CliErr};
use spec::{find_command, main_help, subcommand_help_as};

pub(super) const EXIT_USAGE: i32 = 1;
pub(super) const EXIT_DAEMON: i32 = 2;
pub(super) const EXIT_NOT_READY: i32 = 3;
pub(super) const EXIT_APP: i32 = 4;

pub(super) const PREVIEW_COMMAND: &str = "artifact_preview";

pub(super) const NOT_READY_CODES: &[&str] = &[
    "no_app_connected",
    "unsupported_app",
    "inspection_disabled",
    "control_disabled",
    "recording_disabled",
    "app_disconnected",
];

/// Bytes of video asked for per `record_read` round trip (the app's own maximum).
pub(super) const RECORD_CHUNK_BYTES: u64 = 512 * 1024;
/// Upper bound on a bearer token read via `--token-stdin`.
pub(super) const MAX_STDIN_TOKEN_BYTES: usize = 8 * 1024;

pub fn run_app_cli(prog: &str, raw_args: &[String]) -> i32 {
    run_app_cli_with_alias(prog, raw_args, None)
}

pub fn run_app_cli_with_alias(
    prog: &str,
    raw_args: &[String],
    alias: Option<(&str, &'static str)>,
) -> i32 {
    match run_app_cli_inner(prog, raw_args, alias) {
        Ok(code) => code,
        Err(err) => {
            let mut obj = Map::new();
            obj.insert("ok".into(), json!(false));
            if let Some(c) = err.code {
                obj.insert("code".into(), json!(c));
            }
            obj.insert("error".into(), json!(err.message));
            eprintln!("{}", Value::Object(obj));
            err.exit_code
        }
    }
}

fn run_app_cli_inner(
    prog: &str,
    raw_args: &[String],
    alias: Option<(&str, &'static str)>,
) -> Result<i32, CliErr> {
    if raw_args.is_empty() {
        print!("{}", main_help(prog));
        return Ok(0);
    }

    let (mut globals, rest) = GlobalOpts::extract(raw_args)?;
    if rest.is_empty() {
        print!("{}", main_help(prog));
        return Ok(EXIT_USAGE);
    }

    // Handle top-level and subcommand help before loading config or connecting.
    if rest[0] == "-h" || rest[0] == "--help" {
        print!("{}", main_help(prog));
        return Ok(0);
    }
    if rest[0] == "help" {
        if rest.len() == 1 {
            print!("{}", main_help(prog));
            return Ok(0);
        }
        if let Some(help) = subcommand_help_as(prog, &rest[1], None) {
            print!("{help}");
            return Ok(0);
        }
        return Err(CliErr::bad_args(format!(
            "Unknown command for help: {}",
            rest[1]
        )));
    }

    let sub = rest[0].as_str();
    let sub_args = &rest[1..];
    let command_label = alias.filter(|(from, _)| *from == sub).map(|(_, to)| to);

    if wants_subcommand_help(sub_args) {
        if let Some(help) = subcommand_help_as(prog, sub, command_label) {
            print!("{help}");
            return Ok(0);
        }
        print!("{}", main_help(prog));
        return Ok(0);
    }

    if globals.token_stdin {
        if globals.token.is_some() {
            return Err(CliErr::bad_args("Cannot combine --token and --token-stdin"));
        }
        if sub == "artifact-preview"
            && sub_args
                .iter()
                .take_while(|a| a.as_str() != "--")
                .any(|a| a == "--stdin")
        {
            return Err(CliErr::bad_args(
                "Cannot combine --token-stdin with --stdin",
            ));
        }
        globals.token = Some(read_token_from_reader(&mut io::stdin().lock())?);
    }

    let client = load_connection(
        globals.host,
        globals.port,
        globals.token,
        globals.config_arg,
    )?;
    let ctx = CommandCtx {
        client: &client,
        timeout_s: globals.timeout_s,
        pretty: globals.pretty,
        command_label,
    };

    let spec =
        find_command(sub).ok_or_else(|| CliErr::bad_args(format!("Unknown app command: {sub}")))?;
    (spec.handler)(&ctx, spec, sub_args)
}

#[cfg(test)]
mod tests {
    use super::args::{CaptureAfterOpts, ParsedArgs, SelectorOpts};
    use super::capture::{fetch_recording, save_screenshot, stop_and_fetch_recording};
    use super::client::{artifact_http_error, follow_logs, resolve_token_from, AppClient};
    use super::format::{format_ui_brief, format_ui_diff};
    use super::spec::{subcommand_help_as, FlagKind, COMMANDS, GLOBAL_FLAGS};
    use super::*;
    use base64::Engine;
    use std::cell::RefCell;
    use std::collections::HashSet;
    use std::fs;
    use std::os::unix::fs::PermissionsExt;

    fn strings(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| (*s).to_string()).collect()
    }

    struct FakeLogsClient {
        batches: RefCell<Vec<Result<Value, CliErr>>>,
        sent_since: RefCell<Vec<Option<i64>>>,
    }

    impl AppClient for FakeLogsClient {
        fn status(&self) -> Result<Value, CliErr> {
            unreachable!()
        }

        fn command(&self, _cmd: &str, args: Value, _timeout_s: f64) -> Result<Value, CliErr> {
            self.sent_since
                .borrow_mut()
                .push(args.get("sinceTs").and_then(Value::as_i64));
            self.batches.borrow_mut().remove(0)
        }
    }

    #[test]
    fn logs_follow_dedupes_inclusive_since_and_keeps_same_ms_events() {
        let client = FakeLogsClient {
            batches: RefCell::new(vec![
                Ok(json!({ "result": { "events": [
                    { "ts": 10, "event": "a" },
                    { "ts": 20, "event": "b" }
                ]}})),
                Ok(json!({ "result": { "events": [
                    { "ts": 20, "event": "b" },
                    { "ts": 20, "event": "c" },
                    { "ts": 30, "event": "d" }
                ]}})),
                Ok(json!({ "result": { "events": [
                    { "ts": 30, "event": "d" }
                ]}})),
                Err(CliErr::new(
                    "transient",
                    EXIT_NOT_READY,
                    Some("app_disconnected"),
                )),
                Ok(json!({ "result": { "events": [
                    { "ts": 30, "event": "d" },
                    { "ts": 40, "event": "e" }
                ]}})),
            ]),
            sent_since: RefCell::new(Vec::new()),
        };

        let build_args = |since_ts: Option<i64>| -> Value {
            let mut m = Map::new();
            m.insert("limit".into(), json!(100));
            if let Some(s) = since_ts {
                m.insert("sinceTs".into(), json!(s));
            }
            Value::Object(m)
        };

        let mut out = Vec::new();
        let rc = follow_logs(&client, &build_args, None, 15.0, 0.0, Some(5), &mut out).unwrap();
        assert_eq!(rc, 0);

        let lines: Vec<String> = String::from_utf8(out)
            .unwrap()
            .lines()
            .map(|l| {
                let v: Value = serde_json::from_str(l).unwrap();
                v["event"].as_str().unwrap().to_string()
            })
            .collect();
        assert_eq!(lines, vec!["a", "b", "c", "d", "e"]);
        assert_eq!(
            *client.sent_since.borrow(),
            vec![None, Some(20), Some(30), Some(30), Some(30)]
        );
    }

    #[test]
    fn ui_brief_formats_hierarchical_tree_and_flat_fallback() {
        // 1. Hierarchical `roots` snapshot with header metadata, obscured window, scroll, and truncation.
        let tree_result = json!({
            "width": 1080,
            "height": 2400,
            "screen": "workspace",
            "activeModal": "new_tab",
            "drawerOpen": false,
            "selectedTabId": "tab_abc",
            "connectionState": "CONNECTED",
            "ime": { "visible": true, "heightPx": 740 },
            "focusedNodeId": 131,
            "activeWindow": 1,
            "obscuredWindows": [0],
            "nodeCount": 4,
            "windows": [
                { "index": 0, "type": "activity", "bounds": [0, 0, 1080, 2400], "modal": false },
                { "index": 1, "type": "dialog", "bounds": [0, 420, 1080, 2400], "modal": true }
            ],
            "roots": [
                {
                    "id": 108,
                    "window": 1,
                    "bounds": [0, 420, 1080, 2400],
                    "center": [540, 1410],
                    "kind": "Region",
                    "tag": "new_tab_sheet",
                    "scrollable": true,
                    "scroll": { "y": { "value": 0.0, "max": 1420.0, "reverse": false } },
                    "children": [
                        {
                            "id": 112,
                            "window": 1,
                            "bounds": [40, 460, 400, 520],
                            "center": [220, 490],
                            "kind": "Heading",
                            "text": "New Tab",
                            "heading": true
                        },
                        {
                            "id": 124,
                            "window": 1,
                            "bounds": [40, 540, 500, 640],
                            "center": [270, 590],
                            "tag": "agent_option_shell",
                            "text": "Shell",
                            "clickable": true,
                            "selected": true
                        },
                        {
                            "id": 131,
                            "window": 1,
                            "bounds": [40, 660, 1040, 760],
                            "center": [540, 710],
                            "kind": "TextField",
                            "tag": "new_tab_name_input",
                            "value": "fix-tree",
                            "truncated": true,
                            "originalLength": 20,
                            "editable": true,
                            "focused": true
                        }
                    ]
                }
            ]
        });
        let formatted = format_ui_brief(&tree_result);
        let lines: Vec<&str> = formatted.lines().collect();
        assert_eq!(
            lines,
            vec![
                "# screen=workspace modal=new_tab drawer=closed tab=tab_abc conn=CONNECTED ime=visible(740px) focus=@131",
                "# viewport=1080x2400 active=window[1:dialog,modal] (obscured: window[0:activity]; use --all-windows)",
                "window[1] dialog modal [0,420..1080,2400]:",
                "  @108 region #new_tab_sheet scrollY=0% (can-scroll-down) scrollable:",
                "    @112 heading \"New Tab\"",
                "    @124 #agent_option_shell \"Shell\" selected=true clickable",
                "    @131 textfield #new_tab_name_input val=\"fix-tree\"…[+12] editable focused",
            ]
        );

        // 2. Flat `nodes` fallback when `roots` is absent.
        let flat_result = json!({
            "width": 1080,
            "height": 2400,
            "nodeCount": 2,
            "windows": [
                { "index": 0, "type": "activity" },
                { "index": 1, "type": "popup" }
            ],
            "nodes": [
                {
                    "id": 4,
                    "window": 0,
                    "bounds": [900, 2100, 1060, 2300],
                    "center": [980, 2200],
                    "role": "Button",
                    "description": "Send",
                    "tag": "send_button",
                    "clickable": true
                },
                {
                    "id": 3,
                    "window": 1,
                    "bounds": [0, 2100, 880, 2300],
                    "center": [440, 2200],
                    "text": "Message",
                    "value": "dra\"ft",
                    "tag": "composer_input",
                    "editable": true,
                    "focused": true,
                    "enabled": false,
                    "toggle": "on",
                    "selected": false
                }
            ]
        });
        let flat_formatted = format_ui_brief(&flat_result);
        let flat_lines: Vec<&str> = flat_formatted.lines().collect();
        assert_eq!(
            flat_lines,
            vec![
                "# viewport=1080x2400 windows=0:activity, 1:popup; [x,y] is center",
                "[980,2200] @4 button #send_button desc=\"Send\" clickable",
                "[440,2200] @3 #composer_input \"Message\" val=\"dra\\\"ft\" toggle=on selected=false editable focused disabled window=1",
            ]
        );
    }

    #[test]
    fn read_token_from_reader_trims_and_validates() {
        let mut ok = io::Cursor::new(b"  tok_secret_123\r\n");
        assert_eq!(read_token_from_reader(&mut ok).unwrap(), "tok_secret_123");

        let mut empty = io::Cursor::new(b"   \n\t ");
        assert!(read_token_from_reader(&mut empty).is_err());

        let mut multiline = io::Cursor::new(b"line1\nline2\n");
        assert!(read_token_from_reader(&mut multiline).is_err());

        let mut nul = io::Cursor::new(b"tok\0bad");
        assert!(read_token_from_reader(&mut nul).is_err());

        let huge_bytes = vec![b'a'; MAX_STDIN_TOKEN_BYTES + 1];
        let mut huge = io::Cursor::new(huge_bytes);
        assert!(read_token_from_reader(&mut huge).is_err());
    }

    struct FakeCaptureClient {
        responses: RefCell<Vec<Result<Value, CliErr>>>,
    }

    impl AppClient for FakeCaptureClient {
        fn status(&self) -> Result<Value, CliErr> {
            unreachable!()
        }

        fn command(&self, _cmd: &str, _args: Value, _timeout_s: f64) -> Result<Value, CliErr> {
            self.responses.borrow_mut().remove(0)
        }
    }

    #[test]
    fn screenshot_and_recording_are_mode_0600_and_refuse_symlinks() {
        let dir = crate::sys::util::TempDirGuard::new("agentsterm-capture-sec");

        let png_bytes = b"\x89PNG\r\n\x1a\nsecret-phone-screen";
        let png_b64 = base64::engine::general_purpose::STANDARD.encode(png_bytes);

        // 1. Screenshot writes atomically with mode 0600.
        let shot_path = dir.join("shot.png");
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![Ok(json!({ "result": { "pngBase64": png_b64 } }))]),
        };
        let resp = save_screenshot(&client, 5.0, Some(shot_path.to_str().unwrap())).unwrap();
        assert_eq!(resp["result"]["bytes"], png_bytes.len());
        assert_eq!(fs::read(&shot_path).unwrap(), png_bytes);
        let shot_mode = fs::symlink_metadata(&shot_path)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(shot_mode, 0o600);

        // 2. Screenshot refuses to write through a symlink and leaves victim untouched.
        let victim = dir.join("victim.txt");
        fs::write(&victim, b"untouched").unwrap();
        let shot_link = dir.join("shot-link.png");
        std::os::unix::fs::symlink(&victim, &shot_link).unwrap();
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![Ok(json!({ "result": { "pngBase64": png_b64 } }))]),
        };
        let err = save_screenshot(&client, 5.0, Some(shot_link.to_str().unwrap())).unwrap_err();
        assert_eq!(err.code.as_deref(), Some("io_error"));
        assert_eq!(fs::read(&victim).unwrap(), b"untouched");

        // 3. Recording writes atomically with mode 0600.
        let mp4_bytes = b"\x00\x00\x00\x18ftypmp42-secret-video";
        let chunk_b64 = base64::engine::general_purpose::STANDARD.encode(mp4_bytes);
        let rec_path = dir.join("rec.mp4");
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![Ok(json!({
                "result": { "dataBase64": chunk_b64, "eof": true }
            }))]),
        };
        let (_, written) =
            fetch_recording(&client, 5.0, "rec_1", Some(rec_path.to_str().unwrap())).unwrap();
        assert_eq!(written as usize, mp4_bytes.len());
        assert_eq!(fs::read(&rec_path).unwrap(), mp4_bytes);
        let rec_mode = fs::symlink_metadata(&rec_path)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(rec_mode, 0o600);

        // 4. Recording refuses symlink target and leaves victim untouched.
        let rec_link = dir.join("rec-link.mp4");
        std::os::unix::fs::symlink(&victim, &rec_link).unwrap();
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![Ok(json!({
                "result": { "dataBase64": chunk_b64, "eof": true }
            }))]),
        };
        let err =
            fetch_recording(&client, 5.0, "rec_2", Some(rec_link.to_str().unwrap())).unwrap_err();
        assert_eq!(err.code.as_deref(), Some("io_error"));
        assert_eq!(fs::read(&victim).unwrap(), b"untouched");

        // 5. Mid-stream recording error leaves no partial file at target.
        let failed_rec = dir.join("failed.mp4");
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![
                Ok(json!({ "result": { "dataBase64": chunk_b64, "eof": false } })),
                Err(CliErr::new("disconnect", EXIT_APP, Some("app_error"))),
            ]),
        };
        assert!(
            fetch_recording(&client, 5.0, "rec_3", Some(failed_rec.to_str().unwrap())).is_err()
        );
        assert!(!failed_rec.exists());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn help_text_and_embedded_docs_avoid_world_tmp_capture_paths() {
        let help = main_help("agents_term_app_cli");
        assert!(
            !help.contains(" /tmp/") && !help.contains("`/tmp/"),
            "help should not recommend world-writable /tmp"
        );
        assert!(
            !crate::sys::config::EMBEDDED_LIVE_DEBUGGING_MD.contains(" /tmp/")
                && !crate::sys::config::EMBEDDED_LIVE_DEBUGGING_MD.contains("`/tmp/"),
            "docs/live-debugging.md should not recommend world-writable /tmp"
        );
    }

    #[test]
    fn command_spec_table_and_help_are_complete_and_consistent() {
        let prog = "agents_term_app_cli";
        let main = main_help(prog);

        // Every global flag is documented in main_help, unique, and accepted by GlobalOpts::extract.
        let mut global_tokens = HashSet::new();
        for flag in GLOBAL_FLAGS {
            assert!(
                global_tokens.insert(flag.long),
                "duplicate global flag {}",
                flag.long
            );
            if let Some(short) = flag.short {
                assert!(
                    global_tokens.insert(short),
                    "duplicate global short flag {short}"
                );
            }
            if let Some(alias) = flag.alias {
                assert!(
                    global_tokens.insert(alias),
                    "duplicate global alias {alias}"
                );
            }
            assert!(
                main.contains(flag.long),
                "main_help missing global flag {}",
                flag.long
            );

            let sample = match flag.kind {
                FlagKind::Bool => strings(&[flag.long, "ping"]),
                FlagKind::Value(_) => {
                    let v = match flag.long {
                        "--port" => "7501",
                        "--timeout" => "5",
                        _ => "val",
                    };
                    strings(&[flag.long, v, "ping"])
                }
                FlagKind::MultiValue(_) | FlagKind::Pair(_, _) => {
                    panic!("unexpected global flag kind for {}", flag.long)
                }
            };
            let (_, rest) = GlobalOpts::extract(&sample)
                .unwrap_or_else(|e| panic!("GlobalOpts::extract failed for {}: {e:?}", flag.long));
            assert_eq!(rest, vec!["ping"], "global flag {} not consumed", flag.long);
        }

        // Every command has a unique name, renders --help cleanly, has no flag collisions
        // with global flags, and documents every flag & alias in subcommand_help.
        let mut seen_names = HashSet::new();
        for cmd in COMMANDS {
            assert!(
                seen_names.insert(cmd.name),
                "duplicate command spec: {}",
                cmd.name
            );
            assert!(!cmd.summary.is_empty(), "empty summary for {}", cmd.name);
            assert!(
                !cmd.description.is_empty(),
                "empty description for {}",
                cmd.name
            );
            assert!(
                find_command(cmd.name).is_some(),
                "find_command failed for {}",
                cmd.name
            );
            assert!(
                main.contains(cmd.name),
                "main_help missing command {}",
                cmd.name
            );

            let help = subcommand_help_as(prog, cmd.name, None)
                .unwrap_or_else(|| panic!("missing subcommand_help for {}", cmd.name));
            assert!(
                help.contains(&format!("Usage: {prog} {}", cmd.name)),
                "unexpected Usage line for {}: {help}",
                cmd.name
            );

            let mut cmd_tokens = HashSet::new();
            for flag in cmd.flags {
                assert!(
                    cmd_tokens.insert(flag.long),
                    "duplicate flag {} in {}",
                    flag.long,
                    cmd.name
                );
                assert!(
                    !global_tokens.contains(flag.long),
                    "command {} flag {} collides with a global flag",
                    cmd.name,
                    flag.long
                );
                assert!(
                    help.contains(flag.long),
                    "subcommand_help({}) missing {}",
                    cmd.name,
                    flag.long
                );
                if let Some(short) = flag.short {
                    assert!(
                        cmd_tokens.insert(short),
                        "duplicate short {short} in {}",
                        cmd.name
                    );
                    assert!(
                        help.contains(short),
                        "subcommand_help({}) missing short {short}",
                        cmd.name
                    );
                }
                if let Some(alias) = flag.alias {
                    assert!(
                        cmd_tokens.insert(alias),
                        "duplicate alias {alias} in {}",
                        cmd.name
                    );
                    assert!(
                        !global_tokens.contains(alias),
                        "command {} alias {alias} collides with a global flag",
                        cmd.name
                    );
                    assert!(
                        help.contains(alias),
                        "subcommand_help({}) missing alias {alias}",
                        cmd.name
                    );
                }
            }

            let mut seen_subactions = HashSet::new();
            for action in cmd.subactions {
                assert!(
                    seen_subactions.insert(action.name),
                    "duplicate subaction {} in {}",
                    action.name,
                    cmd.name
                );
                assert!(
                    help.contains(&format!("{prog} {} {}", cmd.name, action.name)),
                    "subcommand_help({}) missing subaction {}",
                    cmd.name,
                    action.name
                );
                let mut action_tokens = HashSet::new();
                for flag in action.flags {
                    assert!(
                        action_tokens.insert(flag.long),
                        "duplicate flag {} in {} {}",
                        flag.long,
                        cmd.name,
                        action.name
                    );
                    assert!(
                        !global_tokens.contains(flag.long),
                        "subaction {} {} flag {} collides with global flag",
                        cmd.name,
                        action.name,
                        flag.long
                    );
                    assert!(
                        help.contains(flag.long),
                        "subcommand_help({}) missing subaction flag {}",
                        cmd.name,
                        flag.long
                    );
                }
            }
        }
    }

    #[test]
    fn global_opts_extract_handles_placement_inline_values_and_double_dash() {
        let argv = strings(&[
            "--host=10.0.0.1",
            "type",
            "--port",
            "7599",
            "--pretty",
            "--timeout=7.5",
            "--",
            "--pretty",
            "--host",
        ]);
        let (opts, rest) = GlobalOpts::extract(&argv).unwrap();
        assert_eq!(opts.host.as_deref(), Some("10.0.0.1"));
        assert_eq!(opts.port, Some(7599));
        assert!(opts.pretty);
        assert_eq!(opts.timeout_s, 7.5);
        assert_eq!(rest, strings(&["type", "--", "--pretty", "--host"]));

        assert!(GlobalOpts::extract(&strings(&["--pretty=true", "ping"])).is_err());
        assert!(GlobalOpts::extract(&strings(&["--token-stdin=1", "ping"])).is_err());
        assert!(GlobalOpts::extract(&strings(&["--port", "notaport", "ping"])).is_err());
        assert!(GlobalOpts::extract(&strings(&["--port", "0", "ping"])).is_err());
        assert!(GlobalOpts::extract(&strings(&["--timeout", "0", "ping"])).is_err());
        assert!(GlobalOpts::extract(&strings(&["--timeout", "-1", "ping"])).is_err());
        assert!(GlobalOpts::extract(&strings(&["--timeout", "1e20", "ping"])).is_err());
        assert!(GlobalOpts::extract(&strings(&["--timeout", "NaN", "ping"])).is_err());
    }

    #[test]
    fn selector_and_capture_after_opts_parse_shared_flags_and_reject_conflicts() {
        let lp_spec = find_command("long-press").unwrap();
        let parsed = ParsedArgs::parse(
            lp_spec,
            &strings(&[
                "--tag",
                "send_button",
                "--exact",
                "--index",
                "1",
                "--duration",
                "950",
                "-s",
                "out.png",
                "--settle",
                "0.25",
            ]),
        )
        .unwrap();
        let sel = SelectorOpts::from_parsed(&parsed).unwrap();
        let cap = CaptureAfterOpts::from_parsed(&parsed).unwrap();
        assert_eq!(sel.tag.as_deref(), Some("send_button"));
        assert!(sel.exact);
        assert_eq!(sel.index, Some(1));
        assert_eq!(parsed.opt_i64("--duration-ms").unwrap(), Some(950));
        assert_eq!(cap.screenshot.as_deref(), Some("out.png"));
        assert_eq!(cap.settle_s, 0.25);

        // Tap target conflict: positional coords + selector flag.
        let tap_spec = find_command("tap").unwrap();
        let parsed_conflict =
            ParsedArgs::parse(tap_spec, &strings(&["10", "20", "--tag", "x"])).unwrap();
        let sel_conflict = SelectorOpts::from_parsed(&parsed_conflict).unwrap();
        assert!(sel_conflict.resolve_tap_target("tap", &[10, 20]).is_err());

        // Type `--clear` alias maps to `--replace`, and `--` allows leading-dash text.
        let type_spec = find_command("type").unwrap();
        let parsed_type = ParsedArgs::parse(
            type_spec,
            &strings(&["--clear", "--field", "Port", "--", "--not-a-flag"]),
        )
        .unwrap();
        assert!(parsed_type.flag("--replace"));
        assert_eq!(parsed_type.value("--field"), Some("Port"));
        assert_eq!(
            parsed_type.take_optional_positional("type").unwrap(),
            Some("--not-a-flag")
        );
    }

    #[test]
    fn artifact_http_error_distinguishes_auth_not_found_and_server_errors() {
        let unauth = artifact_http_error(401, "tab_1", "art_1");
        assert_eq!(unauth.exit_code, EXIT_DAEMON);
        assert_eq!(unauth.code.as_deref(), Some("unauthorized"));
        assert!(unauth.message.contains("Unauthorized"));

        let missing = artifact_http_error(404, "tab_1", "art_1");
        assert_eq!(missing.exit_code, EXIT_USAGE);
        assert_eq!(missing.code.as_deref(), Some("bad_args"));
        assert!(missing.message.contains("not found"));

        let server = artifact_http_error(500, "tab_1", "art_1");
        assert_eq!(server.exit_code, EXIT_DAEMON);
        assert_eq!(server.code.as_deref(), Some("daemon_error"));
        assert!(server.message.contains("HTTP 500"));
    }

    #[test]
    fn resolve_token_skips_empty_env_vars() {
        assert_eq!(
            resolve_token_from(
                None,
                Some(String::new()),
                Some("legacy_tok".to_string()),
                Some("cfg_tok".to_string())
            ),
            "legacy_tok"
        );
        assert_eq!(
            resolve_token_from(
                None,
                Some(String::new()),
                Some(String::new()),
                Some("cfg_tok".to_string())
            ),
            "cfg_tok"
        );
        assert_eq!(
            resolve_token_from(
                Some("flag_tok".to_string()),
                Some("env_tok".to_string()),
                None,
                Some("cfg_tok".to_string())
            ),
            "flag_tok"
        );
    }

    #[test]
    fn duration_and_integer_cli_bounds_reject_overflow_zero_and_negatives() {
        let logs_spec = find_command("logs").unwrap();
        let bad_logs_interval =
            ParsedArgs::parse(logs_spec, &strings(&["--follow", "--interval", "0"])).unwrap();
        assert!(bad_logs_interval
            .opt_duration_s("--interval", false)
            .is_err());
        let huge_logs_interval =
            ParsedArgs::parse(logs_spec, &strings(&["--follow", "--interval", "1e20"])).unwrap();
        assert!(huge_logs_interval
            .opt_duration_s("--interval", false)
            .is_err());
        let bad_limit = ParsedArgs::parse(logs_spec, &strings(&["--limit", "0"])).unwrap();
        assert!(bad_limit.opt_positive_i64("--limit").is_err());

        let logcat_spec = find_command("logcat").unwrap();
        let bad_lines = ParsedArgs::parse(logcat_spec, &strings(&["--lines", "-5"])).unwrap();
        assert!(bad_lines.opt_positive_i64("--lines").is_err());

        let swipe_spec = find_command("swipe").unwrap();
        let bad_swipe = ParsedArgs::parse(
            swipe_spec,
            &strings(&["1", "2", "3", "4", "--duration-ms", "-10"]),
        )
        .unwrap();
        assert!(bad_swipe.opt_non_negative_i64("--duration-ms").is_err());
        let bad_settle = ParsedArgs::parse(
            swipe_spec,
            &strings(&["1", "2", "3", "4", "--settle", "1e20"]),
        )
        .unwrap();
        assert!(CaptureAfterOpts::from_parsed(&bad_settle).is_err());
    }

    #[test]
    fn format_ui_diff_keeps_screenshot_footer_when_diff_missing() {
        let resp = json!({
            "ok": true,
            "result": {},
            "screenshot": "/home/user/.agents-term/tmp/shot.png"
        });
        let out = format_ui_diff("tap", &resp);
        assert!(out.contains("(no uiDiff in response)"));
        assert!(out.contains("# screenshot: /home/user/.agents-term/tmp/shot.png"));
    }

    #[test]
    fn record_stop_rejects_missing_or_empty_recording_id() {
        for payload in [
            json!({ "result": {} }),
            json!({ "result": { "recordingId": "" } }),
        ] {
            let client = FakeCaptureClient {
                responses: RefCell::new(vec![Ok(payload)]),
            };
            let err = stop_and_fetch_recording(&client, 5.0, None, false).unwrap_err();
            assert_eq!(err.exit_code, EXIT_APP);
            assert_eq!(err.code.as_deref(), Some("app_error"));
            assert!(err.message.contains("recordingId"));
        }
    }

    #[test]
    fn subcommand_help_as_renders_alias_name() {
        let help = subcommand_help_as(
            "agentsterm-daemon artifact",
            "artifact-preview",
            Some("preview"),
        )
        .unwrap();
        assert!(
            help.starts_with("Usage: agentsterm-daemon artifact preview "),
            "unexpected help header: {help}"
        );
        assert!(!help.contains("artifact artifact-preview"));
    }
}
