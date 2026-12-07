use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};

use super::client::{CliErr, Client};
use super::spec::{find_flag, CommandSpec, FlagKind, FlagSpec, GLOBAL_FLAGS};

pub(super) struct CommandCtx<'a> {
    pub(super) client: &'a Client,
    pub(super) timeout_s: f64,
    pub(super) pretty: bool,
}

#[derive(Debug, PartialEq)]
pub(super) struct GlobalOpts {
    pub(super) host: Option<String>,
    pub(super) port: Option<u16>,
    pub(super) token: Option<String>,
    pub(super) token_stdin: bool,
    pub(super) config_arg: Option<String>,
    pub(super) timeout_s: f64,
    pub(super) pretty: bool,
}

impl Default for GlobalOpts {
    fn default() -> Self {
        Self {
            host: None,
            port: None,
            token: None,
            token_stdin: false,
            config_arg: None,
            timeout_s: 15.0,
            pretty: false,
        }
    }
}

impl GlobalOpts {
    /// Extracts global flags from anywhere in `raw_args` (before `--`) so they work
    /// before or after the subcommand, returning the parsed global options and the
    /// remaining tokens (preserving `--` and everything after it verbatim).
    pub(super) fn extract(raw_args: &[String]) -> Result<(Self, Vec<String>), CliErr> {
        let mut opts = Self::default();
        let mut rest: Vec<String> = Vec::new();
        let mut i = 0;
        let mut after_double_dash = false;

        while i < raw_args.len() {
            let raw = &raw_args[i];
            if after_double_dash {
                rest.push(raw.clone());
                i += 1;
                continue;
            }
            if raw == "--" {
                after_double_dash = true;
                rest.push(raw.clone());
                i += 1;
                continue;
            }

            let (token, inline) = split_flag(raw);
            let Some(spec) = find_flag(GLOBAL_FLAGS, token) else {
                rest.push(raw.clone());
                i += 1;
                continue;
            };

            match spec.kind {
                FlagKind::Bool => {
                    if inline.is_some() {
                        return Err(CliErr::bad_args(format!(
                            "{} takes no value: {raw}",
                            spec.long
                        )));
                    }
                    match spec.long {
                        "--token-stdin" => opts.token_stdin = true,
                        "--pretty" => opts.pretty = true,
                        other => {
                            return Err(CliErr::bad_args(format!(
                                "Unhandled global boolean flag: {other}"
                            )));
                        }
                    }
                }
                FlagKind::Value(_) => {
                    let val = take_opt_val(raw_args, &mut i, spec.long, inline)?;
                    match spec.long {
                        "--host" => opts.host = Some(val),
                        "--port" => {
                            opts.port =
                                Some(val.parse::<u16>().map_err(|_| {
                                    CliErr::bad_args(format!("Invalid --port: {val}"))
                                })?);
                        }
                        "--token" => opts.token = Some(val),
                        "--config" => opts.config_arg = Some(val),
                        "--timeout" => {
                            let parsed = val.parse::<f64>().map_err(|_| {
                                CliErr::bad_args(format!("Invalid --timeout: {val}"))
                            })?;
                            if !parsed.is_finite() || parsed <= 0.0 {
                                return Err(CliErr::bad_args(format!(
                                    "--timeout must be positive: {val}"
                                )));
                            }
                            opts.timeout_s = parsed;
                        }
                        other => {
                            return Err(CliErr::bad_args(format!(
                                "Unhandled global value flag: {other}"
                            )));
                        }
                    }
                }
                FlagKind::MultiValue(_) | FlagKind::Pair(_, _) => {
                    return Err(CliErr::bad_args(format!(
                        "Unsupported global flag arity: {}",
                        spec.long
                    )));
                }
            }
            i += 1;
        }

        Ok((opts, rest))
    }
}

pub(super) fn wants_subcommand_help(sub_args: &[String]) -> bool {
    for arg in sub_args {
        if arg == "--" {
            return false;
        }
        if arg == "-h" || arg == "--help" {
            return true;
        }
    }
    false
}

/// Spec-driven parsed representation of a subcommand's arguments.
#[derive(Debug, Default)]
pub(super) struct ParsedArgs {
    bools: HashSet<&'static str>,
    values: HashMap<&'static str, Vec<String>>,
    pairs: HashMap<&'static str, (String, String)>,
    positionals: Vec<String>,
}

impl ParsedArgs {
    pub(super) fn parse(spec: &'static CommandSpec, sub_args: &[String]) -> Result<Self, CliErr> {
        Self::parse_flags(spec.name, spec.flags, sub_args)
    }

    pub(super) fn parse_flags(
        cmd_label: &str,
        flags: &'static [FlagSpec],
        sub_args: &[String],
    ) -> Result<Self, CliErr> {
        let mut parsed = Self::default();
        let mut i = 0;
        let mut after_sep = false;

        while i < sub_args.len() {
            let raw = &sub_args[i];
            if after_sep {
                parsed.positionals.push(raw.clone());
                i += 1;
                continue;
            }
            if raw == "--" {
                after_sep = true;
                i += 1;
                continue;
            }

            let (token, inline) = split_flag(raw);
            if let Some(flag_spec) = find_flag(flags, token) {
                match flag_spec.kind {
                    FlagKind::Bool => {
                        if inline.is_some() {
                            return Err(CliErr::bad_args(format!(
                                "{} takes no value: {raw}",
                                flag_spec.long
                            )));
                        }
                        parsed.bools.insert(flag_spec.long);
                    }
                    FlagKind::Value(_) | FlagKind::MultiValue(_) => {
                        let val = take_opt_val(sub_args, &mut i, flag_spec.long, inline)?;
                        parsed.values.entry(flag_spec.long).or_default().push(val);
                    }
                    FlagKind::Pair(first_name, second_name) => {
                        if inline.is_some() {
                            return Err(CliErr::bad_args(format!(
                                "{} requires {first_name} and {second_name}",
                                flag_spec.long
                            )));
                        }
                        let a = next_val(
                            sub_args,
                            &mut i,
                            &format!("{} {first_name}", flag_spec.long),
                        )?;
                        let b = next_val(
                            sub_args,
                            &mut i,
                            &format!("{} {second_name}", flag_spec.long),
                        )?;
                        parsed.pairs.insert(flag_spec.long, (a, b));
                    }
                }
            } else if !raw.starts_with('-') {
                parsed.positionals.push(raw.clone());
            } else {
                return Err(CliErr::bad_args(format!(
                    "Unknown {cmd_label} option: {raw}"
                )));
            }

            i += 1;
        }

        Ok(parsed)
    }

    pub(super) fn flag(&self, long: &str) -> bool {
        self.bools.contains(long)
    }

    pub(super) fn value(&self, long: &str) -> Option<&str> {
        self.values
            .get(long)
            .and_then(|vals| vals.last())
            .map(String::as_str)
    }

    pub(super) fn values(&self, long: &str) -> &[String] {
        self.values.get(long).map(Vec::as_slice).unwrap_or(&[])
    }

    pub(super) fn pair(&self, long: &str) -> Option<(&str, &str)> {
        self.pairs.get(long).map(|(a, b)| (a.as_str(), b.as_str()))
    }

    pub(super) fn positionals(&self) -> &[String] {
        &self.positionals
    }

    pub(super) fn expect_no_positionals(&self, cmd_label: &str) -> Result<(), CliErr> {
        if let Some(extra) = self.positionals.first() {
            return Err(CliErr::bad_args(format!(
                "Unknown {cmd_label} option: {extra}"
            )));
        }
        Ok(())
    }

    pub(super) fn take_optional_positional(&self, cmd_label: &str) -> Result<Option<&str>, CliErr> {
        match self.positionals.as_slice() {
            [] => Ok(None),
            [only] => Ok(Some(only.as_str())),
            [_, extra, ..] => Err(CliErr::bad_args(format!(
                "Unknown {cmd_label} option: {extra}"
            ))),
        }
    }

    pub(super) fn opt_i64(&self, long: &str) -> Result<Option<i64>, CliErr> {
        self.value(long)
            .map(|v| {
                v.parse::<i64>()
                    .map_err(|_| CliErr::bad_args(format!("Invalid {long}")))
            })
            .transpose()
    }

    pub(super) fn opt_u64(&self, long: &str) -> Result<Option<u64>, CliErr> {
        self.value(long)
            .map(|v| {
                v.parse::<u64>()
                    .map_err(|_| CliErr::bad_args(format!("Invalid {long}: {v}")))
            })
            .transpose()
    }

    pub(super) fn opt_finite_f64(&self, long: &str) -> Result<Option<f64>, CliErr> {
        self.value(long)
            .map(|v| {
                let parsed: f64 = v
                    .parse()
                    .map_err(|_| CliErr::bad_args(format!("Invalid {long}")))?;
                if !parsed.is_finite() {
                    return Err(CliErr::bad_args(format!("Invalid {long}")));
                }
                Ok(parsed)
            })
            .transpose()
    }

    pub(super) fn opt_non_negative_f64(&self, long: &str) -> Result<Option<f64>, CliErr> {
        self.opt_finite_f64(long)?
            .map(|v| {
                if v < 0.0 {
                    Err(CliErr::bad_args(format!("Invalid {long}")))
                } else {
                    Ok(v)
                }
            })
            .transpose()
    }

    pub(super) fn opt_positive_f64(&self, long: &str) -> Result<Option<f64>, CliErr> {
        self.opt_finite_f64(long)?
            .map(|v| {
                if v <= 0.0 {
                    Err(CliErr::bad_args(format!("Invalid {long}")))
                } else {
                    Ok(v)
                }
            })
            .transpose()
    }
}

/// Shared UI element selector options (`--tag`, `--text`, `--field`, `--exact`, `--index`, `--xy`).
#[derive(Debug, Default, PartialEq, Eq)]
pub(super) struct SelectorOpts {
    pub(super) tag: Option<String>,
    pub(super) text: Option<String>,
    pub(super) field: Option<String>,
    pub(super) exact: bool,
    pub(super) index: Option<i64>,
    pub(super) xy: Option<(i64, i64)>,
}

impl SelectorOpts {
    pub(super) fn from_parsed(parsed: &ParsedArgs) -> Result<Self, CliErr> {
        let xy = match parsed.pair("--xy") {
            Some((raw_x, raw_y)) => {
                let x = raw_x
                    .parse::<i64>()
                    .map_err(|_| CliErr::bad_args("Invalid --xy X"))?;
                let y = raw_y
                    .parse::<i64>()
                    .map_err(|_| CliErr::bad_args("Invalid --xy Y"))?;
                Some((x, y))
            }
            None => None,
        };
        Ok(Self {
            tag: parsed.value("--tag").map(str::to_string),
            text: parsed.value("--text").map(str::to_string),
            field: parsed.value("--field").map(str::to_string),
            exact: parsed.flag("--exact"),
            index: parsed.opt_i64("--index")?,
            xy,
        })
    }

    pub(super) fn has_element_selector(&self) -> bool {
        self.tag.is_some() || self.text.is_some() || self.field.is_some()
    }

    pub(super) fn has_any_selector_modifier(&self) -> bool {
        self.has_element_selector() || self.exact || self.index.is_some()
    }

    pub(super) fn insert_into_args(&self, args: &mut Map<String, Value>) {
        if let Some(ref tag) = self.tag {
            args.insert("tag".into(), json!(tag));
        }
        if let Some(ref text) = self.text {
            args.insert("text".into(), json!(text));
        }
        if let Some(ref field) = self.field {
            args.insert("field".into(), json!(field));
        }
        if self.exact {
            args.insert("exact".into(), json!(true));
        }
        if let Some(index) = self.index {
            args.insert("index".into(), json!(index));
        }
    }

    /// Resolves a `tap` / `long-press` target from either positional `X Y`, `--xy X Y`,
    /// or `--tag`/`--text`, rejecting ambiguous or missing target combinations.
    pub(super) fn resolve_tap_target(
        &self,
        cmd: &str,
        pos_coords: &[i64],
    ) -> Result<Option<(i64, i64)>, CliErr> {
        if !pos_coords.is_empty() && self.xy.is_some() {
            return Err(CliErr::bad_args(format!(
                "{cmd} takes either X Y or --xy X Y, not both"
            )));
        }
        let coords = if let Some(pair) = self.xy {
            Some(pair)
        } else if pos_coords.is_empty() {
            None
        } else if pos_coords.len() == 2 {
            Some((pos_coords[0], pos_coords[1]))
        } else {
            return Err(CliErr::bad_args(format!("{cmd} needs both X and Y")));
        };

        if coords.is_some() && self.has_any_selector_modifier() {
            return Err(CliErr::bad_args(format!(
                "{cmd} takes either X Y or --tag/--text, not both"
            )));
        }
        if coords.is_none() && !self.has_element_selector() {
            return Err(CliErr::bad_args(format!(
                "{cmd} needs a target: X Y (screenshot pixels), --tag or --text"
            )));
        }
        Ok(coords)
    }
}

/// Shared post-action screenshot capture options (`-s`/`--screenshot`, `--settle`).
#[derive(Debug, PartialEq)]
pub(super) struct CaptureAfterOpts {
    pub(super) screenshot: Option<String>,
    pub(super) settle_s: f64,
}

impl CaptureAfterOpts {
    pub(super) const DEFAULT_SETTLE_S: f64 = 0.6;

    pub(super) fn from_parsed(parsed: &ParsedArgs) -> Result<Self, CliErr> {
        Ok(Self {
            screenshot: parsed.value("--screenshot").map(str::to_string),
            settle_s: parsed
                .opt_non_negative_f64("--settle")?
                .unwrap_or(Self::DEFAULT_SETTLE_S),
        })
    }
}

fn split_flag(arg: &str) -> (&str, Option<&str>) {
    if arg.starts_with("--") {
        if let Some((k, v)) = arg.split_once('=') {
            return (k, Some(v));
        }
    }
    (arg, None)
}

fn next_val(args: &[String], i: &mut usize, flag: &str) -> Result<String, CliErr> {
    if *i + 1 >= args.len() {
        return Err(CliErr::bad_args(format!("Missing value for {flag}")));
    }
    *i += 1;
    Ok(args[*i].clone())
}

fn take_opt_val(
    args: &[String],
    i: &mut usize,
    flag: &str,
    inline: Option<&str>,
) -> Result<String, CliErr> {
    match inline {
        Some(v) => Ok(v.to_string()),
        None => next_val(args, i, flag),
    }
}
