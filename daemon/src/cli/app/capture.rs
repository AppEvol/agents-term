use base64::Engine;
use chrono::Local;
use serde_json::{json, Value};
use std::fs::{self, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::thread;
use std::time::Duration;

use crate::sys::config::{
    agents_term_home, ensure_config_dir, ensure_dir_0700, home_dir, next_atomic_seq, tmp_dir,
};
use crate::sys::util::rand_hex;

use super::client::{AppClient, CliErr};
use super::format::emit;
use super::{EXIT_APP, EXIT_NOT_READY, EXIT_USAGE, PREVIEW_COMMAND, RECORD_CHUNK_BYTES};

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

    fn file_mut(&mut self) -> &mut fs::File {
        self.file
            .as_mut()
            .expect("capture temp file already committed")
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
    tmp.file_mut().write_all(bytes)?;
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
                Local::now().format("%Y%m%d-%H%M%S"),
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
        tmp.file_mut().write_all(&chunk).map_err(io_err)?;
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
    cmd_args: Value,
    timeout_s: f64,
    screenshot_out: Option<&str>,
    settle_s: f64,
    pretty: bool,
) -> Result<i32, CliErr> {
    let mut resp = client.command(command, cmd_args, timeout_s)?;
    if let Some(out) = screenshot_out {
        if settle_s > 0.0 {
            thread::sleep(Duration::from_secs_f64(settle_s));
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
    emit(&resp, pretty);
    Ok(0)
}
