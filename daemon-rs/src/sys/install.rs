//! Native lifecycle management subcommands: `install` and `ensure-running`.
//!
//! Installs the user service or a detached daemon with an `@reboot` crontab entry.

use serde_json::Value;
use std::env;
use std::ffi::{CStr, CString, OsStr};
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::net::TcpListener;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{symlink, OpenOptionsExt, PermissionsExt};
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

use crate::sys::config::{
    bin_dir, daemon_commit, daemon_log_path, daemon_pid_path, detect_tailscale_ip,
    ensure_config_dir, ensure_debugging_docs, ensure_dir_0700, home_dir, is_valid_host,
    is_wildcard_host, load_or_create_config, next_atomic_seq, pairing_uri, save_config, sync_dir,
    write_atomic_file, BUILD_HASH, SERVER_VERSION,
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

pub(crate) fn kill_pid_gracefully(pid: i32) {
    if !pid_alive(pid) || pid == std::process::id() as i32 {
        return;
    }
    unsafe {
        let _ = libc::kill(pid, libc::SIGTERM);
    }
    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline && pid_alive(pid) {
        thread::sleep(Duration::from_millis(100));
    }
    if pid_alive(pid) {
        unsafe {
            let _ = libc::kill(pid, libc::SIGKILL);
        }
    }
}

fn stop_detached() {
    let pid_file = daemon_pid_path();
    if let Ok(raw) = fs::read_to_string(&pid_file) {
        if let Ok(pid) = raw.trim().parse::<i32>() {
            if pid_alive(pid) {
                log_step(&format!("Stopping previous detached daemon (pid {pid})"));
                kill_pid_gracefully(pid);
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
            Command::new("id")
                .arg("-un")
                .output()
                .ok()
                .filter(|o| o.status.success())
                .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
                .filter(|s| is_safe_username(s))
        })
        .unwrap_or_else(|| uid.to_string())
}

fn is_executable_file(path: &Path) -> bool {
    let Ok(meta) = fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() {
        return false;
    }
    let Ok(cpath) = CString::new(path.as_os_str().as_bytes()) else {
        return false;
    };
    unsafe { libc::access(cpath.as_ptr(), libc::X_OK) == 0 }
}

pub(crate) fn cmd_exists(name: &str) -> bool {
    if name.is_empty() || name.bytes().any(|b| b == 0 || b < 0x20 || b == 0x7f) {
        return false;
    }
    if name.contains('/') {
        return is_executable_file(Path::new(name));
    }
    let Some(path_var) = env::var_os("PATH") else {
        return false;
    };
    for dir in env::split_paths(&path_var) {
        if dir.as_os_str().is_empty() {
            continue;
        }
        if is_executable_file(&dir.join(name)) {
            return true;
        }
    }
    false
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
    let out = Command::new("loginctl")
        .args(["show-user", "-p", "Linger", "--value", "--", user])
        .output();
    if let Ok(o) = out {
        if o.status.success() && String::from_utf8_lossy(&o.stdout).trim() == "yes" {
            return true;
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
    if !cmd_exists("loginctl") {
        return false;
    }
    let _ = Command::new("loginctl")
        .args(["enable-linger", "--", user])
        .status();
    if check_linger(user) {
        return true;
    }
    if cmd_exists("sudo") {
        let _ = Command::new("sudo")
            .args(["-n", "loginctl", "enable-linger", "--", user])
            .status();
    }
    check_linger(user)
}

fn systemd_user_ready(user: &str) -> (bool, bool) {
    if env_is_one("AGENTSTERM_NO_SYSTEMD") || !cmd_exists("systemctl") {
        return (false, false);
    }
    let linger = try_enable_linger(user);
    // Give user@<uid>.service a brief window to bring up the user bus after enable-linger.
    let deadline = Instant::now() + Duration::from_secs(if linger { 5 } else { 1 });
    loop {
        ensure_user_bus_env();
        let ok = Command::new("systemctl")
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
    if env_is_one("AGENTSTERM_NO_CRON") || !cmd_exists("crontab") {
        return None;
    }
    let out = Command::new("crontab").arg("-l").output().ok()?;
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
    let Ok(mut child) = Command::new("crontab")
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

    unsafe {
        cmd.pre_exec(|| {
            if libc::setsid() == -1 {
                return Err(std::io::Error::last_os_error());
            }
            Ok(())
        });
    }

    let child = cmd
        .spawn()
        .map_err(|e| format!("Failed to spawn {}: {e}", exe.display()))?;
    let pid = child.id();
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
    if !env_is_one("AGENTSTERM_NO_SYSTEMD") && cmd_exists("systemctl") {
        let _ = Command::new("systemctl")
            .args(["--user", "status", UNIT_NAME, "--no-pager", "-n", "20"])
            .stdout(Stdio::inherit())
            .stderr(Stdio::inherit())
            .status();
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
            let _ = Command::new("systemctl")
                .args(["--user", "daemon-reload"])
                .status();
            let _ = Command::new("systemctl")
                .args(["--user", "enable", "-q", UNIT_NAME])
                .status();
            remove_cron_reboot();
            stop_detached();
            let restart_ok = Command::new("systemctl")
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
    fn username_resolution_and_cmd_exists_are_safe() {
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

        // `cmd_exists` uses direct PATH traversal without invoking a shell.
        assert!(cmd_exists("sh"));
        let sentinel = std::env::temp_dir().join(format!(
            "agentsterm-cmd-exists-sentinel-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        let injection = format!("sh; touch {}", sentinel.display());
        assert!(!cmd_exists(&injection));
        assert!(
            !sentinel.exists(),
            "cmd_exists must never execute shell metacharacters"
        );

        // Non-executable files and directories must not count as existing commands.
        let dir = std::env::temp_dir().join(format!(
            "agentsterm-cmd-exists-dir-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&dir).unwrap();
        assert!(!cmd_exists(dir.to_str().unwrap()));
        let non_exec = dir.join("plain");
        fs::write(&non_exec, b"#!/bin/sh\n").unwrap();
        fs::set_permissions(&non_exec, fs::Permissions::from_mode(0o600)).unwrap();
        assert!(!cmd_exists(non_exec.to_str().unwrap()));
        fs::set_permissions(&non_exec, fs::Permissions::from_mode(0o700)).unwrap();
        assert!(cmd_exists(non_exec.to_str().unwrap()));
        let _ = fs::remove_dir_all(&dir);
    }
}
