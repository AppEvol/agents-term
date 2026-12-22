//! Read-only phone CLI commands: `status`, `ping`, `state`, `logs`, `logcat`, `crash`, `dump`,
//! `ui` and `raw`. Commands that act on the app are in `control.rs`.

use serde_json::{json, Map, Value};
use std::io;

use super::args::{CommandCtx, ParsedArgs, SelectorOpts};
use super::client::{follow_logs, AppClient, CliErr};
use super::format::{emit, format_ui_brief_with_options, UiFormatOptions};
use super::spec::CommandSpec;
use super::EXIT_NOT_READY;

pub(super) fn cmd_status(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;
    let data = ctx.client.status()?;
    emit(&data, ctx.pretty);
    if data.get("ready").and_then(Value::as_bool) == Some(true) {
        Ok(0)
    } else {
        Ok(EXIT_NOT_READY)
    }
}

pub(super) fn cmd_ping(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;
    let resp = ctx.client.command("ping", json!({}), ctx.timeout_s)?;
    emit(&resp, ctx.pretty);
    Ok(0)
}

pub(super) fn cmd_state(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;
    let resp = ctx.client.command("state", json!({}), ctx.timeout_s)?;
    emit(&resp, ctx.pretty);
    Ok(0)
}

pub(super) fn cmd_logs(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;

    let limit = parsed.opt_positive_i64("--limit")?.unwrap_or(100);
    let categories: Vec<String> = parsed.values("--category").to_vec();
    let since = parsed.opt_i64("--since")?;
    let grep = parsed.value("--grep").map(str::to_string);
    let follow = parsed.flag("--follow");
    let interval = parsed
        .opt_duration_s("--interval", false)?
        .unwrap_or(2.0)
        .max(0.05);

    let build_args = |since_ts: Option<i64>| -> Value {
        let mut m = Map::new();
        m.insert("limit".into(), json!(limit));
        if !categories.is_empty() {
            m.insert("categories".into(), json!(categories));
        }
        if let Some(s) = since_ts {
            m.insert("sinceTs".into(), json!(s));
        }
        if let Some(ref g) = grep {
            m.insert("contains".into(), json!(g));
        }
        Value::Object(m)
    };

    if !follow {
        let resp = ctx
            .client
            .command("logs", build_args(since), ctx.timeout_s)?;
        emit(&resp, ctx.pretty);
        return Ok(0);
    }

    let mut stdout = io::stdout().lock();
    follow_logs(
        ctx.client,
        &build_args,
        since,
        ctx.timeout_s,
        interval,
        None,
        &mut stdout,
    )
}

pub(super) fn cmd_logcat(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;

    let lines = parsed.opt_positive_i64("--lines")?.unwrap_or(400);
    let raw = parsed.flag("--raw");
    let resp = ctx
        .client
        .command("logcat", json!({ "lines": lines }), ctx.timeout_s)?;
    emit_raw_or_json(&resp, raw, ctx.pretty);
    Ok(0)
}

pub(super) fn cmd_crash(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;

    let raw = parsed.flag("--raw");
    let resp = ctx.client.command("crash", json!({}), ctx.timeout_s)?;
    emit_raw_or_json(&resp, raw, ctx.pretty);
    Ok(0)
}

pub(super) fn cmd_dump(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;

    let mut args = Map::new();
    args.insert(
        "includeScreenshot".into(),
        json!(!parsed.flag("--no-screenshot")),
    );
    if let Some(note) = parsed.value("--note") {
        args.insert("note".into(), json!(note));
    }
    let resp = ctx
        .client
        .command("dump", Value::Object(args), ctx.timeout_s.max(60.0))?;
    emit(&resp, ctx.pretty);
    Ok(0)
}

pub(super) fn cmd_ui(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;

    let brief = parsed.flag("--brief");
    let bounds = parsed.flag("--bounds");
    let flat = parsed.flag("--flat");
    let max_depth = match parsed.opt_i64("--max-depth")? {
        Some(d) if d < 0 => {
            return Err(CliErr::bad_args(format!(
                "Invalid --max-depth: {d} (must be >= 0)"
            )));
        }
        other => other,
    };
    let selector = SelectorOpts::from_parsed(&parsed)?;
    let mut args = Map::new();
    if parsed.flag("--interactive") {
        args.insert("interactiveOnly".into(), json!(true));
    }
    if parsed.flag("--unmerged") {
        args.insert("unmerged".into(), json!(true));
    }
    if parsed.flag("--include-hidden") {
        args.insert("includeHidden".into(), json!(true));
    }
    if flat {
        args.insert("flat".into(), json!(true));
    }
    if let Some(depth) = max_depth {
        args.insert("maxDepth".into(), json!(depth));
    }
    selector.insert_into_args(&mut args);

    let resp = ctx
        .client
        .command("ui", Value::Object(args), ctx.timeout_s)?;
    if brief {
        if let Some(res) = resp.get("result") {
            let opts = UiFormatOptions {
                include_bounds: bounds,
                flat,
                max_depth: max_depth.and_then(|d| usize::try_from(d).ok()),
            };
            println!("{}", format_ui_brief_with_options(res, opts));
        }
    } else {
        emit(&resp, ctx.pretty);
    }
    Ok(0)
}

pub(super) fn cmd_raw(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    let positionals = parsed.positionals();
    let Some(cmd) = positionals.first().map(String::as_str) else {
        return Err(CliErr::bad_args("raw requires COMMAND [--args JSON]"));
    };

    let flag_args = parsed.value("--args");
    let pos_args = positionals.get(1).map(String::as_str);
    if positionals.len() > 2 {
        return Err(CliErr::bad_args(format!(
            "Unknown raw option: {}",
            positionals[2]
        )));
    }
    if let (Some(_), Some(extra)) = (flag_args, pos_args) {
        return Err(CliErr::bad_args(format!("Unknown raw option: {extra}")));
    }

    let args: Value = match flag_args.or(pos_args) {
        Some(raw_str) => {
            let parsed_json: Value = serde_json::from_str(raw_str)
                .map_err(|e| CliErr::bad_args(format!("--args is not valid JSON: {e}")))?;
            if !parsed_json.is_object() {
                return Err(CliErr::bad_args("--args must be a JSON object"));
            }
            parsed_json
        }
        None => json!({}),
    };

    let resp = ctx.client.command(cmd, args, ctx.timeout_s)?;
    emit(&resp, ctx.pretty);
    Ok(0)
}

fn emit_raw_or_json(resp: &Value, raw: bool, pretty: bool) {
    if raw {
        println!(
            "{}",
            resp.get("result")
                .and_then(|r| r.get("text"))
                .and_then(Value::as_str)
                .unwrap_or("")
        );
    } else {
        emit(resp, pretty);
    }
}
