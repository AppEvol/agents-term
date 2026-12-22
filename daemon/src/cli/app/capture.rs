//! Phone CLI commands that write files (`screenshot`, `artifact-preview`, `record`), safe output
//! file handling, and `run_action`, which runs a control command with its post-action capture.

use base64::Engine;
use jiff::ZonedDateTime;
use serde_json::{json, Map, Value};
use std::env;
use std::fs::{self, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::thread;
use std::time::Duration;

use crate::sys::config::{
    agents_term_home, ensure_config_dir, ensure_dir_0700, home_dir, next_atomic_seq, tmp_dir,
};
use crate::sys::util::rand_hex;

use super::args::{AfterUiMode, CaptureAfterOpts, CommandCtx, ParsedArgs};
use super::client::{AppClient, CliErr};
use super::format::{emit, format_action_ui_brief, format_ui_diff, UiFormatOptions};
use super::spec::CommandSpec;
use super::{EXIT_APP, EXIT_NOT_READY, EXIT_USAGE, PREVIEW_COMMAND, RECORD_CHUNK_BYTES};

/// How long `record start` waits: the user has to approve the recording on the phone, and the
/// app gives up on them after 60 seconds.
const RECORD_START_TIMEOUT_S: f64 = 75.0;
/// Highest `record start --fps` (the app clamps to the same range).
const RECORD_MAX_FPS: u64 = 60;

pub(super) fn expand_tilde(raw: &str) -> PathBuf {
    if raw == "~" {
        return home_dir();
    }
    if let Some(rest) = raw.strip_prefix("~/") {
        return home_dir().join(rest);
    }
    PathBuf::from(raw)
}

pub(super) fn reject_symlink_or_foreign_target(path: &Path) -> io::Result<()> {
    match fs::symlink_metadata(path) {
        Ok(meta) => {
            if meta.file_type().is_symlink() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("refusing to write through symlink {}", path.display()),
                ));
            }
            if meta.is_dir() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("target path is a directory: {}", path.display()),
                ));
            }
            let my_uid = unsafe { libc::geteuid() };
            if meta.uid() != my_uid {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    format!(
                        "refusing to overwrite {} owned by uid {} (expected {})",
                        path.display(),
                        meta.uid(),
                        my_uid
                    ),
                ));
            }
            Ok(())
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(err) => Err(err),
    }
}

pub(super) struct TempCaptureFile {
    path: PathBuf,
    file: Option<fs::File>,
    committed: bool,
}

impl TempCaptureFile {
    fn create_near(target: &Path) -> io::Result<Self> {
        reject_symlink_or_foreign_target(target)?;
        let parent = target
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .unwrap_or_else(|| Path::new("."));
        let tmp_name = format!(
            ".agentsterm-capture.tmp.{}.{}.{}",
            std::process::id(),
            next_atomic_seq(),
            rand_hex(4)
        );
        let tmp_path = parent.join(tmp_name);
        let file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&tmp_path)?;
        file.set_permissions(fs::Permissions::from_mode(0o600))?;
        Ok(Self {
            path: tmp_path,
            file: Some(file),
            committed: false,
        })
    }

    fn write_all(&mut self, bytes: &[u8]) -> io::Result<()> {
        let file = self
            .file
            .as_mut()
            .ok_or_else(|| io::Error::other("capture temp file already committed"))?;
        file.write_all(bytes)
    }

    fn commit(mut self, target: &Path) -> io::Result<()> {
        if let Some(mut f) = self.file.take() {
            f.flush()?;
        }
        reject_symlink_or_foreign_target(target)?;
        fs::rename(&self.path, target)?;
        self.committed = true;
        Ok(())
    }
}

impl Drop for TempCaptureFile {
    fn drop(&mut self) {
        if !self.committed {
            let _ = self.file.take();
            let _ = fs::remove_file(&self.path);
        }
    }
}

pub(super) fn write_capture_file_atomic(target: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut tmp = TempCaptureFile::create_near(target)?;
    tmp.write_all(bytes)?;
    tmp.commit(target)
}

/// Where a screenshot or recording goes: `output` if given, else a new file under
/// `~/.agents-term/tmp/`. Creates the parent directory.
pub(super) fn capture_output_path(
    output: Option<&str>,
    kind: &str,
    ext: &str,
) -> Result<PathBuf, CliErr> {
    let out_path = match output {
        Some(p) => expand_tilde(p),
        None => {
            ensure_config_dir().map_err(|e| {
                CliErr::new(
                    format!("Failed to prepare {}: {e}", agents_term_home().display()),
                    EXIT_USAGE,
                    Some("io_error"),
                )
            })?;
            let dir = tmp_dir();
            ensure_dir_0700(&dir).map_err(|e| {
                CliErr::new(
                    format!("Failed to create {}: {e}", dir.display()),
                    EXIT_USAGE,
                    Some("io_error"),
                )
            })?;
            dir.join(format!(
                "agentsterm-{kind}-{}-{}.{ext}",
                ZonedDateTime::now().strftime("%Y%m%d-%H%M%S"),
                std::process::id()
            ))
        }
    };
    if let Some(parent) = out_path.parent() {
        if !parent.as_os_str().is_empty() {
            let res = if parent.starts_with(agents_term_home()) {
                ensure_dir_0700(parent)
            } else {
                fs::create_dir_all(parent)
            };
            if let Err(e) = res {
                return Err(CliErr::new(
                    format!("Failed to create {}: {e}", parent.display()),
                    EXIT_USAGE,
                    Some("io_error"),
                ));
            }
        }
    }
    Ok(out_path)
}

/// Downloads the app's finished recording chunk by chunk into `output` and returns its path
/// and size.
pub(super) fn fetch_recording(
    client: &dyn AppClient,
    timeout_s: f64,
    recording_id: &str,
    output: Option<&str>,
) -> Result<(PathBuf, u64), CliErr> {
    let bad_chunk = |what: &str| {
        CliErr::new(
            format!("App returned a bad recording chunk: {what}"),
            EXIT_APP,
            Some("app_error"),
        )
    };
    let out_path = capture_output_path(output, "recording", "mp4")?;
    let io_err = |e: std::io::Error| {
        CliErr::new(
            format!("Failed to write {}: {e}", out_path.display()),
            EXIT_USAGE,
            Some("io_error"),
        )
    };
    let mut tmp = TempCaptureFile::create_near(&out_path).map_err(io_err)?;
    let mut offset: u64 = 0;
    loop {
        let resp = client.command(
            "record_read",
            json!({ "recordingId": recording_id, "offset": offset, "length": RECORD_CHUNK_BYTES }),
            timeout_s,
        )?;
        let result = resp.get("result").ok_or_else(|| bad_chunk("no result"))?;
        let chunk = base64::engine::general_purpose::STANDARD
            .decode(
                result
                    .get("dataBase64")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim(),
            )
            .map_err(|e| bad_chunk(&e.to_string()))?;
        tmp.write_all(&chunk).map_err(io_err)?;
        offset += chunk.len() as u64;
        if result.get("eof").and_then(Value::as_bool) == Some(true) {
            break;
        }
        if chunk.is_empty() {
            return Err(bad_chunk("empty before the end of the file"));
        }
    }
    tmp.commit(&out_path).map_err(io_err)?;
    Ok((fs::canonicalize(&out_path).unwrap_or(out_path), offset))
}

pub(super) fn save_screenshot(
    client: &dyn AppClient,
    timeout_s: f64,
    output: Option<&str>,
) -> Result<Value, CliErr> {
    save_png_command(client, "screenshot", json!({}), timeout_s, output)
}

/// Sends `artifact_preview` for `html` and saves the returned PNG, after checking that the
/// connected app build knows the command (older builds would answer "Unknown command").
pub(super) fn save_artifact_preview(
    client: &dyn AppClient,
    html: &str,
    wait_ms: Option<u64>,
    timeout_s: f64,
    output: Option<&str>,
) -> Result<Value, CliErr> {
    let status = client.status()?;
    let commands = status
        .pointer("/activeClient/commands")
        .and_then(Value::as_array);
    if let Some(commands) = commands {
        if !commands.iter().any(|c| c.as_str() == Some(PREVIEW_COMMAND)) {
            return Err(CliErr::new(
                "The connected app build cannot preview artifacts; update the app",
                EXIT_NOT_READY,
                Some("unsupported_app"),
            ));
        }
    }
    let mut args = json!({ "html": html });
    if let Some(ms) = wait_ms {
        args["waitMs"] = json!(ms);
    }
    // The app waits for the page to load (up to 10 s) and then for `waitMs` before capturing.
    let needed_s = wait_ms.unwrap_or(1_500) as f64 / 1000.0 + 15.0;
    save_png_command(
        client,
        PREVIEW_COMMAND,
        args,
        timeout_s.max(needed_s),
        output,
    )
}

/// Runs an app command that answers with `pngBase64`, writes the PNG to `output` (or a file
/// under the daemon's tmp folder) and replaces the Base64 in the response with `path` and `bytes`.
pub(super) fn save_png_command(
    client: &dyn AppClient,
    command: &str,
    args: Value,
    timeout_s: f64,
    output: Option<&str>,
) -> Result<Value, CliErr> {
    let kind = command.replace('_', "-");
    let mut resp = client.command(command, args, timeout_s)?;
    let b64 = resp
        .get_mut("result")
        .and_then(Value::as_object_mut)
        .and_then(|r| r.remove("pngBase64"))
        .and_then(|v| v.as_str().map(str::to_string))
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            CliErr::new(
                format!("App returned no image data for '{command}'"),
                EXIT_APP,
                Some("app_error"),
            )
        })?;

    let bytes = base64::engine::general_purpose::STANDARD
        .decode(b64.trim())
        .map_err(|e| {
            CliErr::new(
                format!("Invalid image base64 from '{command}': {e}"),
                EXIT_APP,
                Some("app_error"),
            )
        })?;

    let out_path = capture_output_path(output, &kind, "png")?;
    write_capture_file_atomic(&out_path, &bytes).map_err(|e| {
        CliErr::new(
            format!("Failed to write {}: {e}", out_path.display()),
            EXIT_USAGE,
            Some("io_error"),
        )
    })?;
    let abs = fs::canonicalize(&out_path).unwrap_or(out_path);
    if let Some(r) = resp.get_mut("result").and_then(Value::as_object_mut) {
        r.insert("path".into(), json!(abs.to_string_lossy()));
        r.insert("bytes".into(), json!(bytes.len()));
    }
    Ok(resp)
}

pub(super) fn run_action(
    client: &dyn AppClient,
    command: &str,
    mut cmd_args: Value,
    timeout_s: f64,
    capture: &CaptureAfterOpts,
    pretty: bool,
) -> Result<i32, CliErr> {
    let mut rpc_timeout_s = timeout_s;
    if let Some(mode) = capture.after_ui {
        let settle_ms = (capture.settle_s * 1000.0).round() as u64;
        if let Some(obj) = cmd_args.as_object_mut() {
            obj.insert("after".into(), json!(mode.wire_value()));
            obj.insert("settleMs".into(), json!(settle_ms));
        }
        rpc_timeout_s = timeout_s + capture.settle_s;
    }

    let mut resp = client.command(command, cmd_args, rpc_timeout_s)?;
    if let Some(out) = capture.screenshot.as_deref() {
        if capture.after_ui.is_none() && capture.settle_s > 0.0 {
            thread::sleep(Duration::from_secs_f64(capture.settle_s));
        }
        let shot = save_screenshot(client, timeout_s, Some(out))?;
        let shot_path = shot
            .get("result")
            .and_then(|r| r.get("path"))
            .cloned()
            .unwrap_or(Value::Null);
        if let Some(obj) = resp.as_object_mut() {
            obj.insert("screenshot".into(), shot_path);
        }
    }

    if capture.brief {
        match capture.after_ui {
            Some(AfterUiMode::Ui) => {
                println!(
                    "{}",
                    format_action_ui_brief(command, &resp, UiFormatOptions::default())
                );
            }
            Some(AfterUiMode::Diff) => {
                println!("{}", format_ui_diff(command, &resp));
            }
            None => emit(&resp, pretty),
        }
    } else {
        emit(&resp, pretty);
    }
    Ok(0)
}

pub(super) fn cmd_screenshot(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse(spec, sub_args)?;
    parsed.expect_no_positionals(spec.name)?;
    let resp = save_screenshot(ctx.client, ctx.timeout_s, parsed.value("--output"))?;
    emit(&resp, ctx.pretty);
    Ok(0)
}

pub(super) fn cmd_artifact_preview(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let parsed = ParsedArgs::parse_flags(ctx.cmd_label(spec), spec.flags, sub_args)?;
    let output = parsed.value("--output");
    let file = parsed.value("--file");
    let mut artifact = parsed.value("--artifact").map(str::to_string);
    let tab = parsed.value("--tab").map(str::to_string);
    let read_stdin = parsed.flag("--stdin");
    let wait_ms = parsed.opt_u64("--wait-ms")?;

    if let Some(pos) = parsed.take_optional_positional("artifact preview")? {
        if artifact.is_some() {
            return Err(CliErr::bad_args(format!(
                "Unknown artifact preview option: {pos}"
            )));
        }
        artifact = Some(pos.to_string());
    }

    let sources = [file.is_some(), artifact.is_some(), read_stdin];
    if sources.iter().filter(|given| **given).count() != 1 {
        return Err(CliErr::bad_args(
            "Give the HTML to preview as exactly one of --file <path>, --stdin or <artifactId>",
        ));
    }

    let html = if let Some(path) = file {
        fs::read_to_string(expand_tilde(path))
            .map_err(|e| CliErr::bad_args(format!("Failed to read {path}: {e}")))?
    } else if let Some(artifact_id) = artifact {
        let tab_id = tab
            .or_else(|| env::var("AGENTSTERM_TAB_ID").ok())
            .map(|t| t.trim().to_string())
            .filter(|t| !t.is_empty())
            .ok_or_else(|| {
                CliErr::bad_args(
                    "Missing tab ID: pass --tab <tabId> or run inside an AgentsTerm tab",
                )
            })?;
        ctx.client.artifact_html(&tab_id, &artifact_id)?
    } else {
        let mut buf = String::new();
        io::stdin()
            .read_to_string(&mut buf)
            .map_err(|e| CliErr::bad_args(format!("Failed to read HTML from stdin: {e}")))?;
        buf
    };
    if html.trim().is_empty() {
        return Err(CliErr::bad_args("The HTML to preview is empty"));
    }

    let resp = save_artifact_preview(ctx.client, &html, wait_ms, ctx.timeout_s, output)?;
    emit(&resp, ctx.pretty);
    Ok(0)
}

pub(super) fn stop_and_fetch_recording(
    client: &dyn AppClient,
    timeout_s: f64,
    output: Option<&str>,
    no_fetch: bool,
) -> Result<Value, CliErr> {
    let mut resp = client.command("record_stop", json!({}), timeout_s)?;
    if !no_fetch {
        let id = resp
            .get("result")
            .and_then(|r| r.get("recordingId"))
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| {
                CliErr::new(
                    "App did not return a recordingId",
                    EXIT_APP,
                    Some("app_error"),
                )
            })?
            .to_string();
        let (path, bytes) = fetch_recording(client, timeout_s, &id, output)?;
        if let Some(r) = resp.get_mut("result").and_then(Value::as_object_mut) {
            r.insert("path".into(), json!(path.to_string_lossy()));
            r.insert("bytes".into(), json!(bytes));
        }
    }
    Ok(resp)
}

pub(super) fn cmd_record(
    ctx: &CommandCtx<'_>,
    spec: &'static CommandSpec,
    sub_args: &[String],
) -> Result<i32, CliErr> {
    let Some(action) = sub_args.first().map(String::as_str) else {
        return Err(CliErr::bad_args("record requires start, stop or status"));
    };
    let Some(action_spec) = spec.subactions.iter().find(|a| a.name == action) else {
        return Err(CliErr::bad_args(format!(
            "Unknown record action: {action} (expected start, stop or status)"
        )));
    };

    let cmd_label = format!("record {action}");
    let parsed = ParsedArgs::parse_flags(&cmd_label, action_spec.flags, &sub_args[1..])?;
    parsed.expect_no_positionals(&cmd_label)?;

    match action {
        "start" => {
            let max_duration = match parsed.value("--max-duration") {
                Some(v) => Some(
                    v.parse::<u64>()
                        .ok()
                        .filter(|n| *n > 0)
                        .ok_or_else(|| CliErr::bad_args(format!("Invalid --max-duration: {v}")))?,
                ),
                None => None,
            };
            let fps = match parsed.value("--fps") {
                Some(v) => Some(
                    v.parse::<u64>()
                        .ok()
                        .filter(|n| (1..=RECORD_MAX_FPS).contains(n))
                        .ok_or_else(|| {
                            CliErr::bad_args(format!(
                                "Invalid --fps: {v} (expected 1 to {RECORD_MAX_FPS})"
                            ))
                        })?,
                ),
                None => None,
            };

            let mut args = Map::new();
            if let Some(secs) = max_duration {
                args.insert("maxDurationSec".into(), json!(secs));
            }
            if let Some(fps) = fps {
                args.insert("fps".into(), json!(fps));
            }
            let resp = ctx.client.command(
                "record_start",
                Value::Object(args),
                ctx.timeout_s.max(RECORD_START_TIMEOUT_S),
            )?;
            emit(&resp, ctx.pretty);
            Ok(0)
        }
        "stop" => {
            let resp = stop_and_fetch_recording(
                ctx.client,
                ctx.timeout_s,
                parsed.value("--output"),
                parsed.flag("--no-fetch"),
            )?;
            emit(&resp, ctx.pretty);
            Ok(0)
        }
        "status" => {
            let resp = ctx
                .client
                .command("record_status", json!({}), ctx.timeout_s)?;
            emit(&resp, ctx.pretty);
            Ok(0)
        }
        other => Err(CliErr::bad_args(format!(
            "Unknown record action: {other} (expected start, stop or status)"
        ))),
    }
}
