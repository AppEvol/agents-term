//! Native lifecycle management subcommands: `install` and `ensure-running`.
//!
//! Installs the user service or a detached daemon with an `@reboot` crontab entry.

use serde_json::Value;
use std::env;
use std::ffi::{CStr, OsStr};
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::net::TcpListener;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::fs::{symlink, OpenOptionsExt, PermissionsExt};
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

use crate::pty::{open_pidfd, pidfd_send_signal};
use crate::sys::config::{
    agents_term_home, bin_dir, daemon_commit, daemon_log_path, daemon_pid_path,
    detect_tailscale_ip, ensure_config_dir, ensure_debugging_docs, ensure_dir_0700, home_dir,
    is_valid_host, is_wildcard_host, load_or_create_config, next_atomic_seq, pairing_uri,
    resolve_system_binary, save_config, sync_dir, write_atomic_file, BUILD_HASH, SERVER_VERSION,
};
use crate::sys::failpoint;
use crate::sys::http_client::http_request;

pub(crate) const UNIT_NAME: &str = "agentsterm-daemon.service";
const CRON_MARKER: &str = "# agentsterm-daemon-reboot";
const MAX_DAEMON_LOG_BYTES: u64 = 5 * 1024 * 1024;

fn log_step(msg: &str) {
    println!(">>> {msg}");
}

fn die(code: i32, msg: &str) -> i32 {
    eprintln!("ERROR: {msg}");
    code
}

fn self_exe() -> PathBuf {
    env::current_exe().unwrap_or_else(|_| bin_dir().join("agentsterm-daemon"))
}

pub(crate) fn env_is_one(key: &str) -> bool {
    env::var(key).map(|v| v.trim() == "1").unwrap_or(false)
}

fn custom_agents_term_home() -> Option<String> {
    env::var("AGENTSTERM_HOME")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

pub(crate) fn probe_info(host: &str, port: u16, token: &str) -> Result<Value, String> {
    let resp = http_request(
        "GET",
        host,
        port,
        "/api/info",
        Some(token),
        None,
        Duration::from_secs(3),
    )
    .map_err(|e| e.to_string())?;
    if resp.status != 200 {
        return Err(format!("HTTP {}", resp.status));
    }
    resp.json().map_err(|e| e.to_string())
}

fn running_matches_target(info: &Value, expected_commit: &str) -> bool {
    let commit = info.get("commit").and_then(Value::as_str).unwrap_or("");
    let build_hash = info.get("buildHash").and_then(Value::as_str).unwrap_or("");
    commit == expected_commit
        || (expected_commit == BUILD_HASH && !build_hash.is_empty() && build_hash == BUILD_HASH)
}

fn pid_alive(pid: i32) -> bool {
    if pid <= 1 {
        return false;
    }
    unsafe { libc::kill(pid, 0) == 0 }
}

fn strip_deleted_suffix(name: &str) -> &str {
    name.strip_suffix(" (deleted)").unwrap_or(name)
}

fn is_daemon_binary_basename(name: &str) -> bool {
    let clean = strip_deleted_suffix(name);
    if clean.is_empty() || clean == "agents_term_app_cli" {
        return false;
    }
    clean == "agentsterm-daemon"
        || clean == "agentsterm-daemon.prev"
        || clean.starts_with("agentsterm-daemon-")
        || clean.starts_with("agentsterm-daemon.")
        || clean.starts_with("real-agentsterm-daemon")
}

fn is_posix_shell_basename(name: &str) -> bool {
    matches!(
        strip_deleted_suffix(name),
        "sh" | "dash" | "bash" | "ash" | "busybox"
    )
}

fn is_serve_subcommand_args(args: &[String]) -> bool {
    match args.first().map(String::as_str) {
        None | Some("serve") => true,
        Some(flag) if flag.starts_with('-') => {
            !matches!(flag, "-h" | "--help" | "-V" | "--version")
        }
        Some(_) => false,
    }
}

fn normalize_path_for_compare(path: &Path) -> PathBuf {
    fs::canonicalize(path).unwrap_or_else(|_| path.components().collect())
}

fn paths_equivalent(a: &Path, b: &Path) -> bool {
    if a == b {
        return true;
    }
    normalize_path_for_compare(a) == normalize_path_for_compare(b)
}

pub(crate) fn parse_proc_cmdline(raw: &[u8]) -> Vec<String> {
    let trimmed = match raw.iter().rposition(|&b| b != 0) {
        Some(last) => &raw[..=last],
        None => return Vec::new(),
    };
    trimmed
        .split(|&b| b == 0)
        .map(|part| String::from_utf8_lossy(part).into_owned())
        .collect()
}

pub(crate) fn parse_proc_environ_agents_term_home(raw: &[u8]) -> Option<PathBuf> {
    let mut agents_term_home: Option<String> = None;
    let mut home: Option<String> = None;
    for entry in raw.split(|&b| b == 0) {
        if entry.is_empty() {
            continue;
        }
        let Ok(s) = std::str::from_utf8(entry) else {
            continue;
        };
        if let Some(val) = s.strip_prefix("AGENTSTERM_HOME=") {
            let trimmed = val.trim();
            if !trimmed.is_empty() {
                agents_term_home = Some(trimmed.to_string());
            }
        } else if let Some(val) = s.strip_prefix("HOME=") {
            if !val.is_empty() {
                home = Some(val.to_string());
            }
        }
    }
    if let Some(override_dir) = agents_term_home {
        return Some(PathBuf::from(override_dir));
    }
    home.map(|h| PathBuf::from(h).join(".agents-term"))
}

pub(crate) fn matches_daemon_identity(
    exe: Option<&Path>,
    cmdline: &[String],
    environ: Option<&[u8]>,
    expected_home: &Path,
) -> bool {
    if cmdline.is_empty() {
        return false;
    }
    let expected_bin_dir = expected_home.join("bin");
    let exe_basename = exe.and_then(|p| p.file_name()).and_then(|n| n.to_str());
    let argv0_basename = Path::new(&cmdline[0])
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("");

    if argv0_basename == "agents_term_app_cli" {
        return false;
    }

    let direct_daemon = exe_basename.is_some_and(is_daemon_binary_basename)
        && is_serve_subcommand_args(&cmdline[1..]);

    let shell_wrapper_daemon = !direct_daemon
        && exe_basename.is_some_and(is_posix_shell_basename)
        && cmdline.len() >= 2
        && {
            let script = Path::new(&cmdline[1]);
            let script_name_ok = script
                .file_name()
                .and_then(|n| n.to_str())
                .is_some_and(is_daemon_binary_basename);
            let script_in_expected_bin = script
                .parent()
                .is_some_and(|p| paths_equivalent(p, &expected_bin_dir));
            script_name_ok && script_in_expected_bin && is_serve_subcommand_args(&cmdline[2..])
        };

    if !direct_daemon && !shell_wrapper_daemon {
        return false;
    }

    if let Some(env_bytes) = environ {
        if let Some(proc_home) = parse_proc_environ_agents_term_home(env_bytes) {
            return paths_equivalent(&proc_home, expected_home);
        }
    }

    if shell_wrapper_daemon {
        return true;
    }
    exe.and_then(Path::parent)
        .is_some_and(|p| paths_equivalent(p, &expected_bin_dir))
}

/// Verifies via `/proc/<pid>/{exe,cmdline,environ}` that `pid` is a live `agentsterm-daemon`
/// server process scoped to `expected_home` (and never `pid <= 1` or the current process).
pub(crate) fn is_daemon_process_for_home(pid: i32, expected_home: &Path) -> bool {
    if pid <= 1 || pid == std::process::id() as i32 || !pid_alive(pid) {
        return false;
    }
    let proc_dir = PathBuf::from(format!("/proc/{pid}"));
    let exe = fs::read_link(proc_dir.join("exe")).ok();
    let Ok(cmdline_raw) = fs::read(proc_dir.join("cmdline")) else {
        return false;
    };
    let cmdline = parse_proc_cmdline(&cmdline_raw);
    let environ = fs::read(proc_dir.join("environ")).ok();
    matches_daemon_identity(exe.as_deref(), &cmdline, environ.as_deref(), expected_home)
}

fn pidfd_wait_exit(pidfd: &OwnedFd, timeout: Duration) -> bool {
    let deadline = Instant::now() + timeout;
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        let timeout_ms = remaining.as_millis().min(i32::MAX as u128) as libc::c_int;
        let mut pfd = libc::pollfd {
            fd: pidfd.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        let rc = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
        if rc > 0 {
            return true;
        }
        if rc == 0 {
            return false;
        }
        if std::io::Error::last_os_error().kind() != std::io::ErrorKind::Interrupted {
            return false;
        }
    }
}

pub(crate) fn kill_pid_gracefully(pid: i32, expected_home: &Path) -> bool {
    if pid <= 1 || pid == std::process::id() as i32 {
        return false;
    }
    let pidfd = open_pidfd(pid as u32);
    if !is_daemon_process_for_home(pid, expected_home) {
        return false;
    }
    if let Some(ref fd) = pidfd {
        if pidfd_wait_exit(fd, Duration::ZERO) {
            return false;
        }
        if !pidfd_send_signal(fd, libc::SIGTERM) {
            return false;
        }
        if !pidfd_wait_exit(fd, Duration::from_secs(3)) {
            let _ = pidfd_send_signal(fd, libc::SIGKILL);
        }
        return true;
    }

    if !pid_alive(pid) {
        return false;
    }
    unsafe {
        let _ = libc::kill(pid, libc::SIGTERM);
    }
    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline && is_daemon_process_for_home(pid, expected_home) {
        thread::sleep(Duration::from_millis(100));
    }
    if is_daemon_process_for_home(pid, expected_home) {
        unsafe {
            let _ = libc::kill(pid, libc::SIGKILL);
        }
    }
    true
}

fn stop_detached() {
    let pid_file = daemon_pid_path();
    let home = agents_term_home();
    if let Ok(raw) = fs::read_to_string(&pid_file) {
        if let Ok(pid) = raw.trim().parse::<i32>() {
            if is_daemon_process_for_home(pid, &home) {
                log_step(&format!("Stopping previous detached daemon (pid {pid})"));
                let _ = kill_pid_gracefully(pid, &home);
            } else if pid_alive(pid) {
                log_step(&format!(
                    "Ignoring stale daemon.pid (pid {pid} is not an agentsterm-daemon for {})",
                    home.display()
                ));
            }
        }
    }
    let _ = fs::remove_file(&pid_file);
}

pub(crate) fn ensure_app_cli_symlinks(exe: &Path) {
    let target_bin_dir = bin_dir();
    if ensure_dir_0700(&target_bin_dir).is_err() {
        return;
    }
    let link_target: PathBuf = if exe.parent() == Some(target_bin_dir.as_path())
        && exe.file_name() == Some(OsStr::new("agentsterm-daemon"))
    {
        PathBuf::from("agentsterm-daemon")
    } else {
        exe.to_path_buf()
    };
    let link_path = target_bin_dir.join("agents_term_app_cli");
    if let Ok(meta) = fs::symlink_metadata(&link_path) {
        if !meta.file_type().is_symlink() {
            return;
        }
    }
    let tmp_link = target_bin_dir.join(format!(
        ".agents_term_app_cli.tmp.{}.{}",
        std::process::id(),
        next_atomic_seq()
    ));
    let _ = fs::remove_file(&tmp_link);
    if symlink(&link_target, &tmp_link).is_ok() {
        let rename_res = failpoint::check_io("install.symlink_before_rename", &link_path)
            .and_then(|()| fs::rename(&tmp_link, &link_path));
        if rename_res.is_ok() {
            let _ = sync_dir(&target_bin_dir);
        } else {
            let _ = fs::remove_file(&tmp_link);
        }
    }
}

pub(crate) fn is_safe_username(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 256
        && !name.starts_with('-')
        && name != "."
        && name != ".."
        && !name.contains(['/', '\\', '\0'])
        && !name.chars().any(|c| c.is_whitespace() || c.is_control())
}

fn username_from_uid(uid: libc::uid_t) -> Option<String> {
    let mut pwd = std::mem::MaybeUninit::<libc::passwd>::uninit();
    let mut buf_len = match unsafe { libc::sysconf(libc::_SC_GETPW_R_SIZE_MAX) } {
        n if n > 0 => (n as usize).clamp(1024, 65_536),
        _ => 1024,
    };
    loop {
        let mut buf = vec![0u8; buf_len];
        let mut result: *mut libc::passwd = std::ptr::null_mut();
        let rc = unsafe {
            libc::getpwuid_r(
                uid,
                pwd.as_mut_ptr(),
                buf.as_mut_ptr().cast::<libc::c_char>(),
                buf.len(),
                &mut result,
            )
        };
        if rc == libc::ERANGE && buf_len < 1024 * 1024 {
            buf_len *= 2;
            continue;
        }
        if rc != 0 || result.is_null() {
            return None;
        }
        let name_ptr = unsafe { (*result).pw_name };
        if name_ptr.is_null() {
            return None;
        }
        let name = unsafe { CStr::from_ptr(name_ptr) }.to_str().ok()?.trim();
        return is_safe_username(name).then(|| name.to_string());
    }
}

fn current_username() -> String {
    let uid = unsafe { libc::geteuid() };
    username_from_uid(uid)
        .or_else(|| {
            let id_bin = resolve_system_binary("id")?;
            Command::new(id_bin)
                .arg("-un")
                .output()
                .ok()
                .filter(|o| o.status.success())
                .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
                .filter(|s| is_safe_username(s))
        })
        .unwrap_or_else(|| uid.to_string())
}

fn ensure_user_bus_env() {
    let uid = unsafe { libc::getuid() };
    let runtime_dir = format!("/run/user/{uid}");
    if env::var("XDG_RUNTIME_DIR")
        .map(|s| s.is_empty())
        .unwrap_or(true)
        && Path::new(&runtime_dir).is_dir()
    {
        env::set_var("XDG_RUNTIME_DIR", &runtime_dir);
    }
    if env::var("DBUS_SESSION_BUS_ADDRESS")
        .map(|s| s.is_empty())
        .unwrap_or(true)
    {
        let bus = format!("{runtime_dir}/bus");
        if Path::new(&bus).exists() {
            env::set_var("DBUS_SESSION_BUS_ADDRESS", format!("unix:path={bus}"));
        }
    }
}

fn check_linger(user: &str) -> bool {
    if !is_safe_username(user) {
        return false;
    }
    if let Some(loginctl) = resolve_system_binary("loginctl") {
        let out = Command::new(loginctl)
            .args(["show-user", "-p", "Linger", "--value", "--", user])
            .output();
        if let Ok(o) = out {
            if o.status.success() && String::from_utf8_lossy(&o.stdout).trim() == "yes" {
                return true;
            }
        }
    }
    Path::new("/var/lib/systemd/linger").join(user).exists()
}

fn try_enable_linger(user: &str) -> bool {
    if !is_safe_username(user) {
        return false;
    }
    if check_linger(user) {
        return true;
    }
    let Some(loginctl) = resolve_system_binary("loginctl") else {
        return false;
    };
    let _ = Command::new(&loginctl)
        .args(["enable-linger", "--", user])
        .status();
    if check_linger(user) {
        return true;
    }
    if let Some(sudo) = resolve_system_binary("sudo") {
        let _ = Command::new(sudo)
            .args(["-n", &loginctl, "enable-linger", "--", user])
            .status();
    }
    check_linger(user)
}

fn systemd_user_ready(user: &str) -> (bool, bool) {
    if env_is_one("AGENTSTERM_NO_SYSTEMD") {
        return (false, false);
    }
    let Some(systemctl) = resolve_system_binary("systemctl") else {
        return (false, false);
    };
    let linger = try_enable_linger(user);
    // Give user@<uid>.service a brief window to bring up the user bus after enable-linger.
    let deadline = Instant::now() + Duration::from_secs(if linger { 5 } else { 1 });
    loop {
        ensure_user_bus_env();
        let ok = Command::new(&systemctl)
            .args(["--user", "show-environment"])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .map(|s| s.success())
            .unwrap_or(false);
        if ok {
            return (true, linger);
        }
        if Instant::now() >= deadline {
            return (false, linger);
        }
        thread::sleep(Duration::from_millis(250));
    }
}

fn validate_no_control_chars(s: &str, label: &str) -> Result<(), String> {
    if s.is_empty() {
        return Err(format!("{label} must not be empty"));
    }
    if s.bytes().any(|b| b < 0x20 || b == 0x7f) {
        return Err(format!("{label} contains disallowed control characters"));
    }
    Ok(())
}

fn shell_quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "'\"'\"'"))
}

pub(crate) fn cron_escape_arg(s: &str) -> String {
    // In crontab(5), unescaped `%` becomes a newline/stdin separator before /bin/sh runs.
    shell_quote(s).replace('%', "\\%")
}

pub(crate) fn systemd_escape_exec_arg(s: &str) -> String {
    let needs_quotes = s.is_empty()
        || s.chars()
            .any(|c| c.is_whitespace() || matches!(c, '"' | '\'' | '\\' | ';'));
    if needs_quotes {
        let escaped = s
            .replace('\\', "\\\\")
            .replace('"', "\\\"")
            .replace('%', "%%")
            .replace('$', "$$");
        format!("\"{escaped}\"")
    } else {
        s.replace('%', "%%").replace('$', "$$")
    }
}

pub(crate) fn systemd_escape_env_line(key: &str, val: &str) -> String {
    let escaped = val
        .replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('%', "%%");
    format!("Environment=\"{key}={escaped}\"\n")
}

pub(crate) fn build_systemd_unit(
    exe: &Path,
    host: &str,
    port: u16,
    custom_home: Option<&str>,
) -> Result<String, String> {
    if !is_valid_host(host) {
        return Err(format!("Invalid host '{host}' for systemd unit"));
    }
    let exe_str = exe
        .to_str()
        .ok_or_else(|| "Daemon binary path is not valid UTF-8".to_string())?;
    validate_no_control_chars(exe_str, "Daemon binary path")?;
    let extra_env = match custom_home {
        Some(dir) => {
            validate_no_control_chars(dir, "AGENTSTERM_HOME")?;
            systemd_escape_env_line("AGENTSTERM_HOME", dir)
        }
        None => String::new(),
    };
    Ok(format!(
        "[Unit]\n\
Description=AgentsTerm VM daemon (Rust)\n\
After=network-online.target tailscaled.service\n\
Wants=network-online.target\n\
\n\
[Service]\n\
Type=simple\n\
ExecStart={} serve --host {} --port {}\n\
Restart=always\n\
RestartSec=3\n\
Environment=PATH=%h/.agents-term/bin:%h/.local/bin:%h/.npm-global/bin:%h/.cargo/bin:/usr/local/bin:/usr/bin:/bin\n\
{}\
\n\
[Install]\n\
WantedBy=default.target\n",
        systemd_escape_exec_arg(exe_str),
        host,
        port,
        extra_env
    ))
}

pub(crate) fn build_cron_reboot_entry(
    exe: &Path,
    host: &str,
    port: u16,
    custom_home: Option<&str>,
) -> Result<String, String> {
    if !is_valid_host(host) {
        return Err(format!("Invalid host '{host}' for crontab entry"));
    }
    let exe_str = exe
        .to_str()
        .ok_or_else(|| "Daemon binary path is not valid UTF-8".to_string())?;
    validate_no_control_chars(exe_str, "Daemon binary path")?;
    let env_prefix = match custom_home {
        Some(dir) => {
            validate_no_control_chars(dir, "AGENTSTERM_HOME")?;
            format!("AGENTSTERM_HOME={} ", cron_escape_arg(dir))
        }
        None => String::new(),
    };
    Ok(format!(
        "@reboot {}{} ensure-running --host {} --port {} {}",
        env_prefix,
        cron_escape_arg(exe_str),
        cron_escape_arg(host),
        port,
        CRON_MARKER
    ))
}

fn read_crontab() -> Option<String> {
    if env_is_one("AGENTSTERM_NO_CRON") {
        return None;
    }
    let crontab = resolve_system_binary("crontab")?;
    let out = Command::new(crontab).arg("-l").output().ok()?;
    if out.status.success() {
        Some(String::from_utf8_lossy(&out.stdout).to_string())
    } else {
        let stderr = String::from_utf8_lossy(&out.stderr).to_ascii_lowercase();
        if stderr.contains("no crontab") {
            Some(String::new())
        } else {
            None
        }
    }
}

fn write_crontab(content: &str) -> bool {
    let Some(crontab) = resolve_system_binary("crontab") else {
        return false;
    };
    let Ok(mut child) = Command::new(crontab)
        .arg("-")
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
    else {
        return false;
    };
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(content.as_bytes());
    }
    child.wait().map(|s| s.success()).unwrap_or(false)
}

fn has_cron_reboot() -> bool {
    read_crontab()
        .map(|c| c.lines().any(|l| l.contains(CRON_MARKER)))
        .unwrap_or(false)
}

fn remove_cron_reboot() {
    let Some(existing) = read_crontab() else {
        return;
    };
    if !existing.contains(CRON_MARKER) {
        return;
    }
    let filtered: Vec<&str> = existing
        .lines()
        .filter(|l| !l.contains(CRON_MARKER))
        .collect();
    let new_content = if filtered.is_empty() {
        String::new()
    } else {
        format!("{}\n", filtered.join("\n"))
    };
    let _ = write_crontab(&new_content);
}

fn install_cron_reboot(exe: &Path, host: &str, port: u16) -> bool {
    let custom_home = custom_agents_term_home();
    let Ok(entry) = build_cron_reboot_entry(exe, host, port, custom_home.as_deref()) else {
        return false;
    };
    let Some(existing) = read_crontab() else {
        return false;
    };
    let mut lines: Vec<String> = existing
        .lines()
        .filter(|l| !l.contains(CRON_MARKER))
        .map(str::to_string)
        .collect();
    lines.push(entry);
    write_crontab(&format!("{}\n", lines.join("\n")))
}

fn rotate_daemon_log_if_needed(log_path: &Path) {
    if let Ok(meta) = fs::metadata(log_path) {
        if meta.len() >= MAX_DAEMON_LOG_BYTES {
            let rotated = log_path.with_file_name("daemon.log.1");
            let _ = fs::rename(log_path, rotated);
        }
    }
}

fn create_cloexec_pipe() -> std::io::Result<(OwnedFd, OwnedFd)> {
    let mut fds = [-1 as libc::c_int; 2];
    #[cfg(target_os = "linux")]
    let rc = unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) };
    #[cfg(not(target_os = "linux"))]
    let rc = unsafe {
        if libc::pipe(fds.as_mut_ptr()) == 0 {
            if libc::fcntl(fds[0], libc::F_SETFD, libc::FD_CLOEXEC) == -1
                || libc::fcntl(fds[1], libc::F_SETFD, libc::FD_CLOEXEC) == -1
            {
                let err = std::io::Error::last_os_error();
                libc::close(fds[0]);
                libc::close(fds[1]);
                return Err(err);
            }
            0
        } else {
            -1
        }
    };
    if rc == -1 {
        return Err(std::io::Error::last_os_error());
    }
    let read_fd = unsafe { OwnedFd::from_raw_fd(fds[0]) };
    let mut write_fd = unsafe { OwnedFd::from_raw_fd(fds[1]) };
    // Ensure the write fd is above stdio (0..=2) so `Command::spawn`'s `dup2` cannot clobber it.
    if write_fd.as_raw_fd() <= 2 {
        let duped = unsafe { libc::fcntl(write_fd.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 3) };
        if duped == -1 {
            return Err(std::io::Error::last_os_error());
        }
        write_fd = unsafe { OwnedFd::from_raw_fd(duped) };
    }
    Ok((read_fd, write_fd))
}

/// Spawns `cmd` fully detached via a POSIX double-fork (`setsid` + `fork` + `_exit(0)`),
/// immediately reaping the intermediate child and returning the grandchild's PID.
fn spawn_detached_with_pid(cmd: &mut Command) -> std::io::Result<u32> {
    let (read_fd, write_fd) = create_cloexec_pipe()?;
    let raw_write_fd = write_fd.as_raw_fd();

    unsafe {
        cmd.pre_exec(move || {
            if libc::setsid() == -1 {
                return Err(std::io::Error::last_os_error());
            }
            let gpid = libc::fork();
            if gpid < 0 {
                return Err(std::io::Error::last_os_error());
            }
            if gpid > 0 {
                let bytes = (gpid as u32).to_ne_bytes();
                let mut written = 0usize;
                while written < bytes.len() {
                    let n = libc::write(
                        raw_write_fd,
                        bytes[written..].as_ptr().cast(),
                        bytes.len() - written,
                    );
                    if n < 0 {
                        if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                            continue;
                        }
                        break;
                    }
                    if n == 0 {
                        break;
                    }
                    written += n as usize;
                }
                libc::_exit(0);
            }
            let _ = libc::close(raw_write_fd);
            Ok(())
        });
    }

    let mut child = cmd.spawn()?;
    let _ = child.wait();
    drop(write_fd);

    let mut pid_bytes = [0u8; std::mem::size_of::<u32>()];
    File::from(read_fd).read_exact(&mut pid_bytes)?;
    Ok(u32::from_ne_bytes(pid_bytes))
}

pub(crate) fn spawn_detached_daemon(exe: &Path, host: &str, port: u16) -> Result<u32, String> {
    if !is_valid_host(host) {
        return Err(format!("Invalid host '{host}'"));
    }
    ensure_config_dir().map_err(|e| format!("Failed to create config dir: {e}"))?;
    let log_path = daemon_log_path();
    rotate_daemon_log_if_needed(&log_path);
    let log_file = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(&log_path)
        .map_err(|e| format!("Failed to open {}: {e}", log_path.display()))?;
    log_file
        .set_permissions(fs::Permissions::from_mode(0o600))
        .map_err(|e| format!("Failed to set permissions on {}: {e}", log_path.display()))?;
    let log_err = log_file
        .try_clone()
        .map_err(|e| format!("Failed to clone log file descriptor: {e}"))?;

    let mut cmd = Command::new(exe);
    cmd.args(["serve", "--host", host, "--port", &port.to_string()])
        .stdin(Stdio::null())
        .stdout(Stdio::from(log_file))
        .stderr(Stdio::from(log_err));

    let pid = spawn_detached_with_pid(&mut cmd)
        .map_err(|e| format!("Failed to spawn {}: {e}", exe.display()))?;
    let _ = write_atomic_file(&daemon_pid_path(), format!("{pid}\n").as_bytes(), 0o600);
    Ok(pid)
}

fn print_tail_diagnostics() {
    let log_path = daemon_log_path();
    if let Ok(content) = fs::read_to_string(&log_path) {
        let lines: Vec<&str> = content.lines().collect();
        let start = lines.len().saturating_sub(20);
        for line in &lines[start..] {
            eprintln!("{line}");
        }
    }
    if !env_is_one("AGENTSTERM_NO_SYSTEMD") {
        if let Some(systemctl) = resolve_system_binary("systemctl") {
            let _ = Command::new(systemctl)
                .args(["--user", "status", UNIT_NAME, "--no-pager", "-n", "20"])
                .stdout(Stdio::inherit())
                .stderr(Stdio::inherit())
                .status();
        }
    }
}

pub fn run_install(host_arg: Option<String>, port: u16, force_restart: bool) -> i32 {
    let exe = self_exe();
    let ts_ip = host_arg
        .filter(|s| !s.trim().is_empty())
        .or_else(|| {
            env::var("AGENTSTERM_HOST")
                .ok()
                .filter(|s| !s.trim().is_empty())
        })
        .or_else(|| detect_tailscale_ip(false));
    let Some(host) = ts_ip else {
        return die(
            3,
            "Tailscale has no IPv4 address (or tailscale CLI not found); run 'sudo tailscale up' and retry, or pass --host.",
        );
    };
    let host = host.trim().to_string();
    if !is_valid_host(&host) {
        return die(
            2,
            &format!("Invalid host '{host}' (expected an IP address or RFC-1123 hostname)"),
        );
    }

    if let Err(err) = ensure_config_dir() {
        return die(1, &format!("Could not create config dir: {err}"));
    }
    ensure_debugging_docs();
    ensure_app_cli_symlinks(&exe);

    let mut cfg = load_or_create_config();
    let next_host = if is_wildcard_host(&host) {
        cfg.host.clone()
    } else {
        Some(host.clone())
    };
    if cfg.host != next_host || cfg.port != Some(port) {
        cfg.host = next_host;
        cfg.port = Some(port);
        let _ = save_config(&cfg);
    }

    let expected_commit = daemon_commit();
    let user = current_username();
    let (systemd_ready, linger_enabled) = systemd_user_ready(&user);

    let already_current = if !force_restart {
        probe_info(&host, port, &cfg.token)
            .ok()
            .map(|info| running_matches_target(&info, &expected_commit))
            .unwrap_or(false)
    } else {
        false
    };

    let mode: String;
    let reboot_status: String;

    if already_current {
        log_step(&format!(
            "Daemon v{SERVER_VERSION} ({}) already running on {host}:{port}; skipping restart to preserve live turns",
            &expected_commit[..expected_commit.len().min(12)]
        ));
        if systemd_ready {
            mode = format!("systemd --user ({UNIT_NAME}, unchanged)");
            reboot_status = if linger_enabled {
                "will survive reboots (systemd --user with linger enabled)".to_string()
            } else {
                format!(
                    "will NOT survive a reboot or logout (could not enable linger; run 'sudo loginctl enable-linger {user}')"
                )
            };
        } else if has_cron_reboot() {
            mode = "detached process (unchanged)".to_string();
            reboot_status = "will survive reboots (via @reboot crontab entry)".to_string();
        } else if install_cron_reboot(&exe, &host, port) {
            log_step("Installed @reboot crontab entry for existing detached daemon");
            mode = "detached process + @reboot crontab (unchanged)".to_string();
            reboot_status = "will survive reboots (via @reboot crontab entry)".to_string();
        } else {
            mode = "detached process (unchanged)".to_string();
            reboot_status = format!(
                "will NOT survive a reboot (systemd --user and crontab are unavailable; run 'sudo loginctl enable-linger {user}' and re-run install --force-restart)"
            );
        }
    } else {
        if systemd_ready {
            let unit_dir = home_dir().join(".config/systemd/user");
            if let Err(err) = fs::create_dir_all(&unit_dir) {
                return die(
                    1,
                    &format!("Could not create {}: {err}", unit_dir.display()),
                );
            }
            let unit_path = unit_dir.join(UNIT_NAME);
            let custom_home = custom_agents_term_home();
            let unit_body = match build_systemd_unit(&exe, &host, port, custom_home.as_deref()) {
                Ok(body) => body,
                Err(err) => return die(2, &err),
            };
            if let Err(err) = fs::write(&unit_path, unit_body) {
                return die(
                    1,
                    &format!("Could not write {}: {err}", unit_path.display()),
                );
            }
            let _ = fs::set_permissions(&unit_path, fs::Permissions::from_mode(0o644));
            log_step(&format!("Installed {}", unit_path.display()));
            let Some(systemctl) = resolve_system_binary("systemctl") else {
                return die(4, "systemctl binary not found.");
            };
            let _ = Command::new(&systemctl)
                .args(["--user", "daemon-reload"])
                .status();
            let _ = Command::new(&systemctl)
                .args(["--user", "enable", "-q", UNIT_NAME])
                .status();
            remove_cron_reboot();
            stop_detached();
            let restart_ok = Command::new(&systemctl)
                .args(["--user", "restart", UNIT_NAME])
                .status()
                .map(|s| s.success())
                .unwrap_or(false);
            if !restart_ok {
                print_tail_diagnostics();
                return die(4, "systemctl --user restart failed.");
            }
            mode = format!("systemd --user ({UNIT_NAME})");
            reboot_status = if linger_enabled {
                "will survive reboots (systemd --user with linger enabled)".to_string()
            } else {
                log_step(&format!(
                    "note: could not enable linger; run 'sudo loginctl enable-linger {user}' so systemd --user starts at boot"
                ));
                format!(
                    "will NOT survive a reboot or logout (could not enable linger; run 'sudo loginctl enable-linger {user}')"
                )
            };
        } else {
            log_step("systemd --user is unavailable; starting a detached process");
            stop_detached();
            let pid = match spawn_detached_daemon(&exe, &host, port) {
                Ok(p) => p,
                Err(err) => return die(4, &err),
            };
            let log_path = daemon_log_path();
            if install_cron_reboot(&exe, &host, port) {
                log_step("Installed @reboot crontab fallback (agentsterm-daemon ensure-running)");
                mode = format!(
                    "detached process + @reboot crontab (pid {pid}, log {})",
                    log_path.display()
                );
                reboot_status = "will survive reboots (via @reboot crontab entry -> agentsterm-daemon ensure-running)".to_string();
            } else {
                mode = format!("detached process (pid {pid}, log {})", log_path.display());
                reboot_status = format!(
                    "will NOT survive a reboot (systemd --user and crontab are unavailable; run 'sudo loginctl enable-linger {user}' and re-run install --force-restart)"
                );
            }
        }
    }

    log_step(&format!(
        "Waiting for the daemon on http://{host}:{port} ..."
    ));
    let deadline = Instant::now() + Duration::from_secs(20);
    let mut last_err: String;
    loop {
        match probe_info(&host, port, &cfg.token) {
            Ok(info) => {
                if running_matches_target(&info, &expected_commit) {
                    let ver = info
                        .get("version")
                        .and_then(Value::as_str)
                        .unwrap_or(SERVER_VERSION);
                    let commit = info
                        .get("commit")
                        .and_then(Value::as_str)
                        .unwrap_or("unknown");
                    let host_name = info
                        .get("hostname")
                        .and_then(Value::as_str)
                        .unwrap_or("unknown");
                    log_step(&format!(
                        "Daemon v{ver} (commit {}) healthy on {host}:{port} (hostname {host_name})",
                        &commit[..commit.len().min(12)]
                    ));
                    break;
                }
                let got = info
                    .get("commit")
                    .and_then(Value::as_str)
                    .unwrap_or("unknown");
                last_err = format!(
                    "daemon reports commit {}, expected {}",
                    &got[..got.len().min(12)],
                    &expected_commit[..expected_commit.len().min(12)]
                );
            }
            Err(err) => {
                last_err = err;
            }
        }
        if Instant::now() >= deadline {
            eprintln!("ERROR: daemon is not healthy on the expected build: {last_err}");
            print_tail_diagnostics();
            return die(4, "the daemon failed its health check (see output above).");
        }
        thread::sleep(Duration::from_millis(500));
    }

    log_step(&format!("Running as {mode}"));
    log_step(&format!("Reboot persistence: {reboot_status}"));
    let uri = pairing_uri(&host, port, &cfg.token);
    println!("Host:  {host}");
    println!("Port:  {port}");
    println!("Token: {}", cfg.token);
    println!();
    println!("{uri}");
    0
}

pub fn run_ensure_running(host_arg: Option<String>, port: u16) -> i32 {
    let cfg = load_or_create_config();
    let Some(host) = host_arg
        .filter(|s| !s.trim().is_empty())
        .or_else(|| cfg.host.clone())
        .or_else(|| detect_tailscale_ip(false))
    else {
        return die(
            3,
            "Tailscale has no IPv4 address (or tailscale CLI not found); run 'sudo tailscale up' and retry, or pass --host.",
        );
    };
    let host = host.trim().to_string();
    if !is_valid_host(&host) {
        return die(
            2,
            &format!("Invalid host '{host}' (expected an IP address or RFC-1123 hostname)"),
        );
    }

    // Wait up to 60s for the bind interface (e.g. tailscale0 after reboot) or an existing daemon.
    let deadline = Instant::now() + Duration::from_secs(60);
    loop {
        if probe_info(&host, port, &cfg.token).is_ok() {
            return 0;
        }
        if TcpListener::bind(format!("{host}:{port}")).is_ok() {
            break;
        }
        if Instant::now() >= deadline {
            break;
        }
        thread::sleep(Duration::from_secs(1));
    }

    if probe_info(&host, port, &cfg.token).is_ok() {
        return 0;
    }

    let exe = self_exe();
    match spawn_detached_daemon(&exe, &host, port) {
        Ok(_) => 0,
        Err(err) => die(1, &err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn build_systemd_unit_escapes_specials_and_rejects_injection() {
        let normal = build_systemd_unit(
            Path::new("/home/alice/.agents-term/bin/agentsterm-daemon"),
            "127.0.0.1",
            7501,
            None,
        )
        .unwrap();
        assert!(normal.contains(
            "ExecStart=/home/alice/.agents-term/bin/agentsterm-daemon serve --host 127.0.0.1 --port 7501\n"
        ));
        assert!(!normal.contains("AGENTSTERM_HOME="));

        // Spaces, quotes, `$`, and `%` in paths and custom home are safely quoted/escaped.
        let special = build_systemd_unit(
            Path::new("/opt/my dir/100%bin/$daemon"),
            "my-vm.tail1234.ts.net",
            7502,
            Some("/var/tmp/my \"100%\" home"),
        )
        .unwrap();
        assert!(special.contains(
            "ExecStart=\"/opt/my dir/100%%bin/$$daemon\" serve --host my-vm.tail1234.ts.net --port 7502\n"
        ));
        assert!(
            special.contains("Environment=\"AGENTSTERM_HOME=/var/tmp/my \\\"100%%\\\" home\"\n")
        );

        // Injection payloads in host, exe, or custom home are rejected.
        assert!(
            build_systemd_unit(Path::new("/usr/bin/daemon"), "127.0.0.1 --evil", 7501, None)
                .is_err()
        );
        assert!(build_systemd_unit(
            Path::new("/usr/bin/daemon"),
            "127.0.0.1\nExecStart=/bin/sh",
            7501,
            None
        )
        .is_err());
        assert!(build_systemd_unit(Path::new("/usr/bin/daemon"), "host%h", 7501, None).is_err());
        assert!(build_systemd_unit(
            Path::new("/usr/bin/daemon\nExecStart=/bin/sh"),
            "127.0.0.1",
            7501,
            None
        )
        .is_err());
        assert!(build_systemd_unit(
            Path::new("/usr/bin/daemon"),
            "127.0.0.1",
            7501,
            Some("/tmp/home\nExecStartPre=/bin/sh")
        )
        .is_err());
    }

    #[test]
    fn build_cron_reboot_entry_escapes_percent_and_rejects_injection() {
        let entry = build_cron_reboot_entry(
            Path::new("/home/a b/100%bin/agentsterm-daemon"),
            "100.64.0.1",
            7501,
            Some("/home/a'b/50%home"),
        )
        .unwrap();
        assert!(entry.starts_with("@reboot "));
        assert!(!entry.contains('\n'));
        assert!(!entry.contains('\r'));
        // Every `%` in the crontab entry must be escaped as `\%`.
        for (idx, _) in entry.match_indices('%') {
            assert!(
                idx > 0 && entry.as_bytes()[idx - 1] == b'\\',
                "unescaped '%' at index {idx} in cron entry: {entry}"
            );
        }

        // Reject newline/NUL/host injection.
        assert!(build_cron_reboot_entry(
            Path::new("/usr/bin/daemon"),
            "127.0.0.1\n* * * * * /bin/evil",
            7501,
            None
        )
        .is_err());
        assert!(build_cron_reboot_entry(
            Path::new("/usr/bin/daemon\n* * * * * /bin/evil"),
            "127.0.0.1",
            7501,
            None
        )
        .is_err());
        assert!(build_cron_reboot_entry(
            Path::new("/usr/bin/daemon"),
            "127.0.0.1",
            7501,
            Some("/tmp/h\0bad")
        )
        .is_err());
    }

    #[test]
    fn username_resolution_and_system_binary_lookup_are_safe() {
        let os_user = username_from_uid(unsafe { libc::geteuid() });
        assert!(
            os_user.as_deref().is_some_and(is_safe_username),
            "expected valid OS username from getpwuid_r, got {os_user:?}"
        );
        assert!(is_safe_username("alice"));
        assert!(!is_safe_username(""));
        assert!(!is_safe_username("--all"));
        assert!(!is_safe_username("../root"));
        assert!(!is_safe_username("alice\nroot"));
        assert!(!is_safe_username("alice bob"));

        // `resolve_system_binary` uses direct directory checks without invoking a shell.
        assert!(resolve_system_binary("sh").is_some());
        let sentinel = std::env::temp_dir().join(format!(
            "agentsterm-sysbin-sentinel-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        let injection = format!("sh; touch {}", sentinel.display());
        assert!(resolve_system_binary(&injection).is_none());
        assert!(
            !sentinel.exists(),
            "resolve_system_binary must never execute shell metacharacters"
        );
    }

    #[test]
    fn matches_daemon_identity_verifies_exe_cmdline_and_agents_term_home() {
        let home_a = Path::new("/tmp/home-a");
        let home_b = Path::new("/tmp/home-b");
        let env_a = b"HOME=/home/alice\0AGENTSTERM_HOME=/tmp/home-a\0PATH=/usr/bin\0";
        let env_b = b"HOME=/home/alice\0AGENTSTERM_HOME=/tmp/home-b\0";
        let env_default_alice = b"HOME=/home/alice\0AGENTSTERM_HOME=\0";

        // NUL-delimited cmdline parsing.
        assert_eq!(
            parse_proc_cmdline(b"/bin/agentsterm-daemon\0serve\0--port\x007501\0"),
            vec!["/bin/agentsterm-daemon", "serve", "--port", "7501"]
        );
        assert!(parse_proc_cmdline(b"").is_empty());
        assert!(parse_proc_cmdline(b"\0\0").is_empty());

        // Environ AGENTSTERM_HOME / HOME resolution.
        assert_eq!(
            parse_proc_environ_agents_term_home(env_a),
            Some(PathBuf::from("/tmp/home-a"))
        );
        assert_eq!(
            parse_proc_environ_agents_term_home(env_default_alice),
            Some(PathBuf::from("/home/alice/.agents-term"))
        );

        let serve_cmd = vec![
            "/tmp/home-a/bin/agentsterm-daemon".to_string(),
            "serve".to_string(),
            "--host".to_string(),
            "127.0.0.1".to_string(),
        ];

        // Genuine daemon for home_a matches (including post-replace `(deleted)` and `.prev`).
        assert!(matches_daemon_identity(
            Some(Path::new("/tmp/home-a/bin/agentsterm-daemon")),
            &serve_cmd,
            Some(env_a),
            home_a,
        ));
        assert!(matches_daemon_identity(
            Some(Path::new("/tmp/home-a/bin/agentsterm-daemon (deleted)")),
            &serve_cmd,
            Some(env_a),
            home_a,
        ));
        assert!(matches_daemon_identity(
            Some(Path::new("/tmp/home-a/bin/agentsterm-daemon.prev")),
            &serve_cmd,
            Some(env_a),
            home_a,
        ));

        // Same binary running under a DIFFERENT AGENTSTERM_HOME must NOT match home_a.
        assert!(!matches_daemon_identity(
            Some(Path::new("/tmp/home-a/bin/agentsterm-daemon")),
            &serve_cmd,
            Some(env_b),
            home_a,
        ));
        assert!(matches_daemon_identity(
            Some(Path::new("/tmp/home-a/bin/agentsterm-daemon")),
            &serve_cmd,
            Some(env_b),
            home_b,
        ));

        // Non-serve daemon subcommands and agents_term_app_cli must NOT match.
        for subcmd in ["install", "rollback-watch", "app", "pairing", "--help"] {
            let cmd = vec![
                "/tmp/home-a/bin/agentsterm-daemon".to_string(),
                subcmd.to_string(),
            ];
            assert!(
                !matches_daemon_identity(
                    Some(Path::new("/tmp/home-a/bin/agentsterm-daemon")),
                    &cmd,
                    Some(env_a),
                    home_a,
                ),
                "subcommand {subcmd} must not match daemon server identity"
            );
        }
        assert!(!matches_daemon_identity(
            Some(Path::new("/tmp/home-a/bin/agentsterm-daemon")),
            &[
                "/tmp/home-a/bin/agents_term_app_cli".to_string(),
                "status".to_string()
            ],
            Some(env_a),
            home_a,
        ));

        // Unrelated processes (including those with `agentsterm-daemon` in args) must NOT match.
        for (exe, argv) in [
            ("/usr/bin/sleep", vec!["sleep", "60"]),
            (
                "/usr/bin/vim",
                vec!["vim", "/tmp/home-a/bin/agentsterm-daemon"],
            ),
            (
                "/usr/bin/grep",
                vec!["grep", "agentsterm-daemon", "daemon.log"],
            ),
            (
                "/bin/sh",
                vec!["sh", "-c", "sleep 60; # agentsterm-daemon serve"],
            ),
        ] {
            let cmd: Vec<String> = argv.into_iter().map(str::to_string).collect();
            assert!(
                !matches_daemon_identity(Some(Path::new(exe)), &cmd, Some(env_a), home_a),
                "unrelated process {exe} {cmd:?} must not match"
            );
        }

        // Shell wrapper script inside `<expected_home>/bin/` running `serve` matches only its home.
        let wrapper_cmd = vec![
            "/bin/sh".to_string(),
            "/tmp/home-a/bin/agentsterm-daemon".to_string(),
            "serve".to_string(),
        ];
        assert!(matches_daemon_identity(
            Some(Path::new("/bin/dash")),
            &wrapper_cmd,
            Some(env_a),
            home_a,
        ));
        assert!(!matches_daemon_identity(
            Some(Path::new("/bin/dash")),
            &wrapper_cmd,
            Some(env_b),
            home_a,
        ));
    }

    #[test]
    fn kill_pid_gracefully_refuses_non_daemon_and_wrong_home_processes() {
        let _guard = failpoint::env_lock();
        let base = std::env::temp_dir().join(format!(
            "agentsterm-pid-verify-test-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        let home_a = base.join("home-a");
        let home_b = base.join("home-b");
        fs::create_dir_all(home_a.join("bin")).unwrap();
        fs::create_dir_all(home_b.join("bin")).unwrap();

        // Invalid PIDs and own PID are always rejected.
        assert!(!kill_pid_gracefully(-1, &home_a));
        assert!(!kill_pid_gracefully(0, &home_a));
        assert!(!kill_pid_gracefully(1, &home_a));
        assert!(!kill_pid_gracefully(std::process::id() as i32, &home_a));

        // 1. Live unrelated process (`sleep`) even with matching AGENTSTERM_HOME must NOT be killed.
        let mut sleeper =
            Command::new(resolve_system_binary("sleep").unwrap_or_else(|| "/bin/sleep".into()))
                .arg("30")
                .env("AGENTSTERM_HOME", &home_a)
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .expect("spawn sleep");
        let sleeper_pid = sleeper.id() as i32;
        assert!(!is_daemon_process_for_home(sleeper_pid, &home_a));
        assert!(!kill_pid_gracefully(sleeper_pid, &home_a));
        assert!(
            sleeper.try_wait().unwrap().is_none(),
            "unrelated sleep process must remain alive"
        );

        // `stop_detached` must remove stale `daemon.pid` without signaling `sleep`.
        let prev_home = env::var_os("AGENTSTERM_HOME");
        env::set_var("AGENTSTERM_HOME", &home_a);
        let pid_file = daemon_pid_path();
        fs::write(&pid_file, format!("{sleeper_pid}\n")).unwrap();
        stop_detached();
        assert!(!pid_file.exists(), "stale daemon.pid should be cleaned up");
        assert!(
            sleeper.try_wait().unwrap().is_none(),
            "stop_detached must not kill an unrelated process whose PID was reused"
        );
        let _ = sleeper.kill();
        let _ = sleeper.wait();

        // 2. A daemon wrapper running under `home_b` must NOT be killed when scoped to `home_a`,
        //    and MUST be stopped cleanly when scoped to `home_b`.
        let wrapper_b = home_b.join("bin/agentsterm-daemon");
        // Use a non-execing shell loop so `/proc/<pid>/cmdline` stays `/bin/sh .../agentsterm-daemon serve`.
        fs::write(&wrapper_b, b"#!/bin/sh\nwhile true; do sleep 1; done\n").unwrap();
        fs::set_permissions(&wrapper_b, fs::Permissions::from_mode(0o755)).unwrap();
        let mut daemon_b = Command::new(&wrapper_b)
            .args(["serve", "--host", "127.0.0.1", "--port", "17599"])
            .env("AGENTSTERM_HOME", &home_b)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .expect("spawn home_b wrapper");
        let pid_b = daemon_b.id() as i32;

        // Wait briefly for execve to settle into `/proc/<pid>/cmdline`.
        let settle_deadline = Instant::now() + Duration::from_secs(2);
        while Instant::now() < settle_deadline && !is_daemon_process_for_home(pid_b, &home_b) {
            thread::sleep(Duration::from_millis(20));
        }
        assert!(
            is_daemon_process_for_home(pid_b, &home_b),
            "expected wrapper_b to verify as daemon for home_b"
        );
        assert!(
            !is_daemon_process_for_home(pid_b, &home_a),
            "daemon for home_b must NOT match home_a"
        );
        assert!(
            !kill_pid_gracefully(pid_b, &home_a),
            "kill_pid_gracefully must refuse to signal a daemon belonging to another AGENTSTERM_HOME"
        );
        assert!(
            daemon_b.try_wait().unwrap().is_none(),
            "home_b daemon must remain alive after wrong-home kill attempt"
        );

        assert!(
            kill_pid_gracefully(pid_b, &home_b),
            "kill_pid_gracefully should stop verified daemon for matching home_b"
        );
        let _ = daemon_b.wait();

        match prev_home {
            Some(v) => env::set_var("AGENTSTERM_HOME", v),
            None => env::remove_var("AGENTSTERM_HOME"),
        }
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn spawn_detached_with_pid_returns_grandchild_pid_and_leaves_no_zombie() {
        let _guard = failpoint::env_lock();
        let dir = env::temp_dir().join(format!(
            "agentsterm-install-detached-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&dir).unwrap();
        let marker = dir.join("marker.txt");
        let my_pid = std::process::id();

        let mut cmd = Command::new("/bin/sh");
        cmd.args([
            "-c",
            "printf '%s %s\\n' \"$$\" \"$PPID\" > \"$1.tmp\" && mv \"$1.tmp\" \"$1\"",
            "--",
        ])
        .arg(&marker)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());

        let returned_pid = spawn_detached_with_pid(&mut cmd).expect("spawn_detached_with_pid");

        let deadline = Instant::now() + Duration::from_secs(5);
        while !marker.is_file() && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(10));
        }
        let content = fs::read_to_string(&marker).expect("detached command should write marker");
        let mut parts = content.split_whitespace();
        let actual_pid: u32 = parts.next().unwrap().parse().unwrap();
        let actual_ppid: u32 = parts.next().unwrap().parse().unwrap();

        assert_eq!(returned_pid, actual_pid);
        assert_ne!(actual_ppid, my_pid);

        let proc_dir = PathBuf::from(format!("/proc/{actual_pid}"));
        let reap_deadline = Instant::now() + Duration::from_secs(2);
        while proc_dir.exists() && Instant::now() < reap_deadline {
            thread::sleep(Duration::from_millis(10));
        }
        assert!(!proc_dir.exists());

        let mut status: libc::c_int = 0;
        let rc = unsafe { libc::waitpid(actual_pid as libc::pid_t, &mut status, libc::WNOHANG) };
        assert_eq!(rc, -1);
        assert_eq!(
            std::io::Error::last_os_error().raw_os_error(),
            Some(libc::ECHILD)
        );

        let mut bad_cmd = Command::new("/nonexistent/agentsterm-definitely-missing-binary");
        bad_cmd
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        let err = spawn_detached_with_pid(&mut bad_cmd).expect_err("missing binary must fail");
        assert_eq!(err.kind(), std::io::ErrorKind::NotFound);

        let _ = fs::remove_dir_all(&dir);
    }
}
