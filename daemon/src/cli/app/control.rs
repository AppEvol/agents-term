//! Phone CLI commands that act on the app: `tap`, `long-press`, `swipe`, `scroll`, `type`, `key`
//! and `wait`. Read-only commands are in `inspect.rs`.

use serde_json::{json, Map, Value};
use std::thread;
use std::time::{Duration, Instant};

use super::args::{CaptureAfterOpts, CommandCtx, ParsedArgs, SelectorOpts, MAX_CLI_DURATION_S};
use super::capture::run_action;
use super::client::{AppClient, CliErr};
use super::format::{collect_tree_nodes, emit, node_matches_selector};
use super::spec::CommandSpec;
use super::EXIT_APP;

const NAMED_KEYS: &[&str] = &[
    "back",
    "enter",
    "tab",
    "esc",
    "backspace",
    "delete",
    "space",
    "up",
    "down",
    "left",
    "right",
    "home",
    "end",
    "pgup",
    "pgdn",
];

fn normalize_key_alias(token: &str) -> &str {
    match token {
        "escape" => "esc",
        "return" => "enter",
        "del" => "delete",
        "pageup" => "pgup",
        "pagedown" => "pgdn",
        other => other,
    }
}

pub(super) fn parse_key_chord(raw: &str) -> Result<String, CliErr> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(CliErr::bad_args(
            "key requires KEY (e.g. back, enter, tab, esc, up, ctrl+c, alt+b, shift+tab)",
        ));
    }
    let lowered = trimmed.to_ascii_lowercase();
    let parts: Vec<&str> = lowered.split('+').collect();
    if parts.iter().any(|p| p.is_empty()) {
        return Err(CliErr::bad_args(format!(
            "Invalid key '{raw}' (expected named key or modifier chord like ctrl+c, shift+tab)"
        )));
    }

    let (&raw_base, raw_mods) = parts
        .split_last()
        .ok_or_else(|| CliErr::bad_args(format!("Invalid key '{raw}'")))?;
    let base = normalize_key_alias(raw_base);

    let mut seen_ctrl = false;
    let mut seen_alt = false;
    let mut seen_shift = false;
    let mut mods: Vec<&str> = Vec::with_capacity(raw_mods.len());
    for &m in raw_mods {
        let dup = match m {
            "ctrl" => {
                let prev = seen_ctrl;
                seen_ctrl = true;
                prev
            }
            "alt" => {
                let prev = seen_alt;
                seen_alt = true;
                prev
            }
            "shift" => {
                let prev = seen_shift;
                seen_shift = true;
                prev
            }
            _ => {
                return Err(CliErr::bad_args(format!(
                    "Invalid key modifier '{m}' in '{raw}' (supported modifiers: ctrl, alt, shift)"
                )));
            }
        };
        if dup {
            return Err(CliErr::bad_args(format!(
                "Duplicate modifier '{m}' in key '{raw}'"
            )));
        }
        mods.push(m);
    }

    let is_named = NAMED_KEYS.contains(&base);
    let is_single_alnum = base.len() == 1
        && base
            .as_bytes()
            .first()
            .is_some_and(|b| b.is_ascii_lowercase() || b.is_ascii_digit());

    if mods.is_empty() {
        if !is_named {
            return Err(CliErr::bad_args(format!(
                "Invalid key '{raw}' (supported: {}, or modifier chords like ctrl+c, alt+b, shift+tab)",
                NAMED_KEYS.join(", ")
            )));
        }
        return Ok(base.to_string());
    }

    if base == "back" || (!is_named && !is_single_alnum) {
        return Err(CliErr::bad_args(format!(
            "Invalid key '{base}' in chord '{raw}' (expected a-z, 0-9, or a named key)"
        )));
    }

    mods.push(base);
    Ok(mods.join("+"))
}

pub(super) fn cmd_tap(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    run_tap_or_long_press(ctx, spec, sub_args, "tap")
}

pub(super) fn cmd_long_press(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    run_tap_or_long_press(ctx, spec, sub_args, "long_press")
}

fn run_tap_or_long_press(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
    wire_cmd: &str,
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    let selector = SelectorOpts::from_parsed(&parsed)?;
    let capture = CaptureAfterOpts::from_parsed(&parsed)?;

    let mut pos_coords = Vec::with_capacity(parsed.positionals().len());
    for raw in parsed.positionals() {
        pos_coords.push(
            raw.parse::<i64>()
                .map_err(|_| CliErr::bad_args(format!("Invalid coordinate: {raw}")))?,
        );
    }

    let coords = selector.resolve_tap_target(spec.name, &pos_coords)?;

    let mut args = Map::new();
    selector.insert_into_args(&mut args);
    if let Some((x, y)) = coords {
        args.insert("x".into(), json!(x));
        args.insert("y".into(), json!(y));
    }
    if let Some(duration_ms) = parsed.opt_non_negative_i64("--duration-ms")? {
        args.insert("durationMs".into(), json!(duration_ms));
    }

    run_action(
        ctx.client,
        wire_cmd,
        Value::Object(args),
        ctx.timeout_s,
        &capture,
        ctx.pretty,
    )
}

pub(super) fn cmd_swipe(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    let capture = CaptureAfterOpts::from_parsed(&parsed)?;
    let duration_ms = parsed.opt_non_negative_i64("--duration-ms")?.unwrap_or(300);
    let hold_ms = parsed.opt_non_negative_i64("--hold-ms")?.unwrap_or(0);

    let mut coords = Vec::with_capacity(parsed.positionals().len());
    for raw in parsed.positionals() {
        coords.push(
            raw.parse::<i64>()
                .map_err(|_| CliErr::bad_args(format!("Invalid swipe coord: {raw}")))?,
        );
    }
    if coords.len() != 4 {
        return Err(CliErr::bad_args(
            "swipe requires X1 Y1 X2 Y2 (screenshot pixels)",
        ));
    }

    let args = json!({
        "x1": coords[0],
        "y1": coords[1],
        "x2": coords[2],
        "y2": coords[3],
        "durationMs": duration_ms,
        "holdMs": hold_ms,
    });
    let stroke_s = (duration_ms.saturating_add(hold_ms) as f64 / 1000.0).min(MAX_CLI_DURATION_S);

    run_action(
        ctx.client,
        "swipe",
        args,
        ctx.timeout_s.max(stroke_s + 10.0),
        &capture,
        ctx.pretty,
    )
}

pub(super) fn cmd_scroll(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    let selector = SelectorOpts::from_parsed(&parsed)?;
    let capture = CaptureAfterOpts::from_parsed(&parsed)?;
    let pos_dir = parsed.take_optional_positional(spec.name)?;
    let direction = parsed.value("--direction").or(pos_dir).unwrap_or("down");

    let dir_lower = direction.to_lowercase();
    if !matches!(dir_lower.as_str(), "up" | "down" | "left" | "right") {
        return Err(CliErr::bad_args(format!(
            "Invalid scroll direction '{direction}' (expected: up, down, left, right)"
        )));
    }

    let mut args = Map::new();
    selector.insert_into_args(&mut args);
    if let Some(amount) = parsed.opt_finite_f64("--amount")? {
        args.insert("amount".into(), json!(amount));
    }
    args.insert("direction".into(), json!(dir_lower));

    run_action(
        ctx.client,
        "scroll",
        Value::Object(args),
        ctx.timeout_s,
        &capture,
        ctx.pretty,
    )
}

pub(super) fn cmd_type(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    let selector = SelectorOpts::from_parsed(&parsed)?;
    let capture = CaptureAfterOpts::from_parsed(&parsed)?;
    let input_text = parsed
        .take_optional_positional(spec.name)?
        .ok_or_else(|| CliErr::bad_args("type requires TEXT argument"))?;

    let mut args = Map::new();
    selector.insert_into_args(&mut args);
    if parsed.flag("--replace") {
        args.insert("replace".into(), json!(true));
    }
    if parsed.flag("--submit") {
        args.insert("submit".into(), json!(true));
    }
    args.insert("text".into(), json!(input_text));

    run_action(
        ctx.client,
        "type",
        Value::Object(args),
        ctx.timeout_s,
        &capture,
        ctx.pretty,
    )
}

pub(super) fn cmd_key(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    let capture = CaptureAfterOpts::from_parsed(&parsed)?;
    let raw_key = parsed.take_optional_positional(spec.name)?.ok_or_else(|| {
        CliErr::bad_args(
            "key requires KEY (e.g. back, enter, tab, esc, up, ctrl+c, alt+b, shift+tab)",
        )
    })?;
    let key = parse_key_chord(raw_key)?;

    run_action(
        ctx.client,
        "key",
        json!({ "key": key }),
        ctx.timeout_s,
        &capture,
        ctx.pretty,
    )
}

pub(super) fn cmd_wait(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;
    let selector = SelectorOpts::from_parsed(&parsed)?;
    if !selector.has_element_selector() {
        return Err(CliErr::bad_args("wait needs --id, --tag or --text"));
    }

    let gone = parsed.flag("--gone");
    let wait_timeout = parsed
        .opt_duration_s("--wait-timeout", false)?
        .unwrap_or(10.0);
    let interval = parsed.opt_duration_s("--interval", true)?.unwrap_or(0.4);

    let mut ui_args = Map::new();
    selector.insert_into_args(&mut ui_args);

    let started = Instant::now();
    loop {
        let resp = ctx
            .client
            .command("ui", Value::Object(ui_args.clone()), ctx.timeout_s)?;
        let nodes: Vec<Value> = resp
            .get("result")
            .map(|res| {
                collect_tree_nodes(res)
                    .into_iter()
                    .filter(|n| {
                        node_matches_selector(
                            n,
                            selector.id,
                            selector.tag.as_deref(),
                            selector.text.as_deref(),
                            selector.exact,
                        )
                    })
                    .cloned()
                    .collect()
            })
            .unwrap_or_default();
        let waited_ms = started.elapsed().as_millis() as u64;
        if (!nodes.is_empty()) != gone {
            emit(
                &json!({
                    "ok": true,
                    "waitedMs": waited_ms,
                    "gone": gone,
                    "nodes": nodes,
                }),
                ctx.pretty,
            );
            return Ok(0);
        }
        if started.elapsed().as_secs_f64() >= wait_timeout {
            let what = if gone {
                "still on screen"
            } else {
                "not on screen"
            };
            return Err(CliErr::new(
                format!("Element is {what} after {wait_timeout}s"),
                EXIT_APP,
                Some("wait_timeout"),
            ));
        }
        thread::sleep(Duration::from_secs_f64(interval.max(0.05)));
    }
}
