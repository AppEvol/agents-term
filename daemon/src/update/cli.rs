//! The `update`, `rollback` and rollback-watchdog subcommands. Updates requested by the app go
//! through `manager.rs`.

use serde_json::Value;
use std::env;
use std::fs;
use std::path::Path;
use std::process::Command;
use std::thread;
use std::time::{Duration, Instant};

use crate::sys::config::{
    detect_tailscale_ip, installed_daemon_path, is_wildcard_host, load_or_create_config,
    prev_daemon_path, resolve_system_binary, staged_daemon_path, update_pending_path,
};
use crate::sys::install::{env_is_one, probe_info, spawn_detached_daemon, UNIT_NAME};
use crate::sys::log::{log_error, log_info, log_warn};
use crate::sys::util::now_ms;

use super::staging::{
    backup_current_binary_if_healthy, clear_last_error, clear_pending_update, download_and_stage,
    info_matches_hash, is_executable_file, is_self_update_supported, read_pending_update,
    record_last_error, restore_prev_into_installed, rollback_watch_restore_and_clear,
    rollback_watch_timeout_secs, stop_stuck_daemon_for_this_home, swap_staged_into_installed,
    write_pending_update,
};
use super::verify::{read_installed_binary_hash, validate_build_hash, validate_version_tag};
use super::PendingUpdate;

pub(super) fn probe_host_for_bind_host(host: &str) -> &str {
    let trimmed = host.trim();
    if !is_wildcard_host(trimmed) {
        return trimmed;
    }
    match trimmed {
        "::" | "[::]" => "::1",
        _ => "127.0.0.1",
    }
}

pub(super) fn run_rollback_watch(
    host: String,
    port: u16,
    target_hash: String,
    timeout_secs: u64,
    use_systemd: bool,
) -> i32 {
    env::remove_var("AGENTSTERM_DAEMON_COMMIT");
    let cfg = load_or_create_config();
    let probe_host = probe_host_for_bind_host(&host);

    // Give the parent daemon a brief window to finish graceful shutdown and execv().
    thread::sleep(Duration::from_millis(250));

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(1));
    let mut last_err = "no response yet".to_string();

    while Instant::now() < deadline {
        match probe_info(probe_host, port, &cfg.token) {
            Ok(info) => {
                if info_matches_hash(&info, &target_hash) {
                    clear_pending_update();
                    log_info(&format!(
                        "rollback-watch confirmed target build {} is healthy on {probe_host}:{port}",
                        crate::sys::util::short_hash(&target_hash)
                    ));
                    return 0;
                }
                let got = info
                    .get("commit")
                    .or_else(|| info.get("buildHash"))
                    .and_then(Value::as_str)
                    .unwrap_or("unknown");
                if !update_pending_path().exists() {
                    // Already rolled back (e.g., by crash-loop guard or manual rollback) and healthy.
                    log_info(&format!(
                        "rollback-watch observed update-pending.json cleared and daemon healthy on {got}; exiting"
                    ));
                    return 0;
                }
                last_err = format!(
                    "daemon reported build {}, expected {}",
                    crate::sys::util::short_hash(got),
                    crate::sys::util::short_hash(&target_hash)
                );
            }
            Err(err) => {
                last_err = err;
            }
        }
        thread::sleep(Duration::from_millis(300));
    }

    let short_target = crate::sys::util::short_hash(&target_hash);
    let reason = format!(
        "Updated daemon ({short_target}) failed to become healthy within {timeout_secs}s ({last_err}); automatically rolled back to previous build."
    );
    let restored = match rollback_watch_restore_and_clear(&reason, &target_hash) {
        Ok(path) => path,
        Err(err) => {
            log_error(&err);
            return 1;
        }
    };

    stop_stuck_daemon_for_this_home();

    let systemctl = (use_systemd && !env_is_one("AGENTSTERM_NO_SYSTEMD"))
        .then(|| resolve_system_binary("systemctl"))
        .flatten();
    if let Some(systemctl_bin) = systemctl {
        let status = Command::new(systemctl_bin)
            .args(["--user", "restart", UNIT_NAME])
            .status();
        match status {
            Ok(s) if s.success() => {
                log_info("rollback-watch restarted restored daemon via systemctl --user");
            }
            other => {
                log_warn(&format!(
                    "rollback-watch systemctl restart failed ({other:?}); falling back to detached spawn"
                ));
                if let Err(err) = spawn_detached_daemon(&restored, &host, port) {
                    log_error(&format!(
                        "rollback-watch failed to spawn restored daemon: {err}"
                    ));
                    return 1;
                }
            }
        }
    } else if let Err(err) = spawn_detached_daemon(&restored, &host, port) {
        log_error(&format!(
            "rollback-watch failed to spawn restored daemon: {err}"
        ));
        return 1;
    }

    let recovery_deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < recovery_deadline {
        if probe_info(probe_host, port, &cfg.token).is_ok() {
            log_info("rollback-watch confirmed restored previous daemon is healthy");
            return 0;
        }
        thread::sleep(Duration::from_millis(250));
    }
    log_error("rollback-watch restored previous binary but daemon did not become healthy in 10s");
    1
}

struct UpdateCliArgs {
    version: Option<String>,
    expected_hash: Option<String>,
    stage_only: bool,
    force: bool,
    host: Option<String>,
    port_override: Option<u16>,
    help: bool,
}

fn next_required_cli_value<'a>(
    args: &'a [String],
    i: &mut usize,
    flag: &str,
) -> Result<&'a str, String> {
    if *i + 1 >= args.len() {
        return Err(format!("{flag} requires a value"));
    }
    *i += 1;
    Ok(args[*i].as_str())
}

fn parse_update_cli_args(args: &[String]) -> Result<UpdateCliArgs, String> {
    let mut out = UpdateCliArgs {
        version: None,
        expected_hash: None,
        stage_only: false,
        force: false,
        host: None,
        port_override: None,
        help: false,
    };
    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "-h" || arg == "--help" {
            out.help = true;
            return Ok(out);
        } else if arg == "--expected-hash" {
            out.expected_hash =
                Some(next_required_cli_value(args, &mut i, "--expected-hash")?.to_string());
        } else if let Some(v) = arg.strip_prefix("--expected-hash=") {
            out.expected_hash = Some(v.to_string());
        } else if arg == "--stage-only" {
            out.stage_only = true;
        } else if arg == "--force" {
            out.force = true;
        } else if arg == "--host" {
            out.host = Some(next_required_cli_value(args, &mut i, "--host")?.to_string());
        } else if let Some(v) = arg.strip_prefix("--host=") {
            out.host = Some(v.to_string());
        } else if arg == "--port" {
            let v = next_required_cli_value(args, &mut i, "--port")?;
            match v.parse::<u16>() {
                Ok(p) if p >= 1 => out.port_override = Some(p),
                _ => return Err(format!("Invalid --port value '{v}'")),
            }
        } else if let Some(v) = arg.strip_prefix("--port=") {
            match v.parse::<u16>() {
                Ok(p) if p >= 1 => out.port_override = Some(p),
                _ => return Err(format!("Invalid --port value '{v}'")),
            }
        } else if !arg.starts_with('-') && out.version.is_none() {
            out.version = Some(arg.clone());
        } else {
            return Err(format!("Unknown argument for update: {arg}"));
        }
        i += 1;
    }
    Ok(out)
}

struct RollbackCliArgs {
    host: Option<String>,
    port_override: Option<u16>,
    help: bool,
}

fn parse_rollback_cli_args(args: &[String]) -> Result<RollbackCliArgs, String> {
    let mut out = RollbackCliArgs {
        host: None,
        port_override: None,
        help: false,
    };
    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "-h" || arg == "--help" {
            out.help = true;
            return Ok(out);
        } else if arg == "--host" {
            out.host = Some(next_required_cli_value(args, &mut i, "--host")?.to_string());
        } else if let Some(v) = arg.strip_prefix("--host=") {
            out.host = Some(v.to_string());
        } else if arg == "--port" {
            let v = next_required_cli_value(args, &mut i, "--port")?;
            match v.parse::<u16>() {
                Ok(p) if p >= 1 => out.port_override = Some(p),
                _ => return Err(format!("Invalid --port value '{v}'")),
            }
        } else if let Some(v) = arg.strip_prefix("--port=") {
            match v.parse::<u16>() {
                Ok(p) if p >= 1 => out.port_override = Some(p),
                _ => return Err(format!("Invalid --port value '{v}'")),
            }
        } else {
            return Err(format!("Unknown argument for rollback: {arg}"));
        }
        i += 1;
    }
    Ok(out)
}

/// CLI entrypoint for `agentsterm-daemon update <version> [--expected-hash HASH] [--stage-only] [--force] [--host HOST] [--port PORT]`.
#[allow(clippy::too_many_lines)] // Self-update CLI staging, backup, swap, and auto-rollback orchestration.
pub fn run_update_cli(args: &[String], default_port: u16) -> i32 {
    if !is_self_update_supported() {
        eprintln!("ERROR: Self-update is disabled via AGENTSTERM_DISABLE_SELF_UPDATE=1");
        return 1;
    }

    let parsed = match parse_update_cli_args(args) {
        Ok(p) => p,
        Err(err) => {
            eprintln!("ERROR: {err}");
            return 2;
        }
    };
    if parsed.help {
        println!(
            "usage: agentsterm-daemon update [<version>] [--expected-hash HASH] [--stage-only] [--force] [--host HOST] [--port PORT]"
        );
        return 0;
    }
    let UpdateCliArgs {
        version,
        expected_hash,
        stage_only,
        force,
        host,
        port_override,
        help: _,
    } = parsed;

    let target_version = version.unwrap_or_else(|| "latest".to_string());
    if let Err(err) = validate_version_tag(&target_version) {
        eprintln!("ERROR: {err}");
        return 2;
    }
    if let Some(ref h) = expected_hash {
        if let Err(err) = validate_build_hash(h) {
            eprintln!("ERROR: {err}");
            return 2;
        }
    }

    let staged = match download_and_stage(&target_version, expected_hash.as_deref(), |phase| {
        println!(">>> Self-update phase: {phase}");
    }) {
        Ok(s) => s,
        Err(err) => {
            eprintln!("ERROR: {err}");
            return 3;
        }
    };

    if stage_only {
        println!(
            ">>> Staged verified daemon build {} at {}",
            staged.build_hash,
            staged.staged_path.display()
        );
        return 0;
    }

    let installed = installed_daemon_path();
    if !force && installed.is_file() {
        if let Ok(installed_hash) = read_installed_binary_hash(&installed) {
            if installed_hash.eq_ignore_ascii_case(&staged.build_hash) {
                let _ = fs::remove_file(&staged.staged_path);
                println!(
                    ">>> Installed daemon already matches target build {} (use --force to reinstall)",
                    staged.build_hash
                );
                return 0;
            }
        }
    }

    let prev_hash = match backup_current_binary_if_healthy(&staged.build_hash) {
        Ok(h) => h,
        Err(err) => {
            eprintln!("ERROR: Failed to back up current daemon binary: {err}");
            let _ = fs::remove_file(&staged.staged_path);
            return 1;
        }
    };

    let prior_pending = read_pending_update();
    let pending = PendingUpdate {
        target_hash: staged.build_hash.clone(),
        previous_hash: prev_hash,
        started_at: now_ms(),
        attempts: 0,
    };
    if let Err(err) = write_pending_update(&pending) {
        eprintln!("ERROR: {err}");
        let _ = fs::remove_file(&staged.staged_path);
        return 1;
    }

    let new_bin = match swap_staged_into_installed(&staged.staged_path) {
        Ok(p) => p,
        Err(err) => {
            match prior_pending {
                Some(ref prev) => {
                    let _ = write_pending_update(prev);
                }
                None => clear_pending_update(),
            }
            eprintln!("ERROR: Failed to replace installed daemon binary: {err}");
            return 1;
        }
    };

    let cfg = load_or_create_config();
    let effective_host = host.or(cfg.host);
    let effective_port = port_override.or(cfg.port).unwrap_or(default_port);

    let install_ok = run_install_child(&new_bin, effective_host.as_deref(), effective_port, true);
    if install_ok {
        clear_pending_update();
        clear_last_error();
        return 0;
    }

    let err_msg = format!(
        "CLI update to build {} failed during install; attempting automatic rollback",
        crate::sys::util::short_hash(&staged.build_hash)
    );
    eprintln!("ERROR: {err_msg}");
    record_last_error(&err_msg, Some(&staged.build_hash));

    if is_executable_file(&prev_daemon_path()) {
        match restore_prev_into_installed() {
            Ok(restored) => {
                clear_pending_update();
                let _ =
                    run_install_child(&restored, effective_host.as_deref(), effective_port, true);
            }
            Err(err) => {
                eprintln!("ERROR: Auto-rollback failed to restore previous binary: {err}");
            }
        }
    }
    4
}

/// CLI entrypoint for `agentsterm-daemon rollback [--host HOST] [--port PORT]`
/// (and `~/.agents-term/bin/agentsterm-daemon.prev rollback`).
pub fn run_rollback_cli(args: &[String], default_port: u16) -> i32 {
    let parsed = match parse_rollback_cli_args(args) {
        Ok(p) => p,
        Err(err) => {
            eprintln!("ERROR: {err}");
            return 2;
        }
    };
    if parsed.help {
        println!("usage: agentsterm-daemon rollback [--host HOST] [--port PORT]");
        return 0;
    }
    let RollbackCliArgs {
        host,
        port_override,
        help: _,
    } = parsed;

    let restored = match restore_prev_into_installed() {
        Ok(p) => p,
        Err(err) => {
            eprintln!("ERROR: {err}");
            return 1;
        }
    };
    clear_pending_update();
    clear_last_error();
    let _ = fs::remove_file(staged_daemon_path());

    let cfg = load_or_create_config();
    let effective_host = host.or(cfg.host);
    let effective_port = port_override.or(cfg.port).unwrap_or(default_port);

    if run_install_child(&restored, effective_host.as_deref(), effective_port, true) {
        0
    } else {
        4
    }
}

/// CLI entrypoint for `agentsterm-daemon rollback-watch ...`.
#[allow(clippy::too_many_lines)] // Rollback watchdog CLI argument parsing and health polling loop.
pub fn run_rollback_watch_cli(args: &[String], default_port: u16) -> i32 {
    let mut host: Option<String> = None;
    let mut port: u16 = default_port;
    let mut target_hash: Option<String> = None;
    let mut timeout_secs: u64 = rollback_watch_timeout_secs();
    let mut use_systemd = false;

    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "--host" {
            if i + 1 >= args.len() {
                eprintln!("ERROR: --host requires a value");
                return 2;
            }
            i += 1;
            let v = args[i].trim();
            if v.is_empty() {
                eprintln!("ERROR: --host value must not be empty");
                return 2;
            }
            host = Some(v.to_string());
        } else if let Some(v) = arg.strip_prefix("--host=") {
            let v = v.trim();
            if v.is_empty() {
                eprintln!("ERROR: --host value must not be empty");
                return 2;
            }
            host = Some(v.to_string());
        } else if arg == "--port" {
            if i + 1 >= args.len() {
                eprintln!("ERROR: --port requires a value");
                return 2;
            }
            i += 1;
            match args[i].parse::<u16>() {
                Ok(p) if p >= 1 => port = p,
                _ => {
                    eprintln!("ERROR: Invalid --port value '{}'", args[i]);
                    return 2;
                }
            }
        } else if let Some(v) = arg.strip_prefix("--port=") {
            match v.parse::<u16>() {
                Ok(p) if p >= 1 => port = p,
                _ => {
                    eprintln!("ERROR: Invalid --port value '{v}'");
                    return 2;
                }
            }
        } else if arg == "--target-hash" {
            if i + 1 >= args.len() {
                eprintln!("ERROR: --target-hash requires a value");
                return 2;
            }
            i += 1;
            let v = args[i].trim();
            if v.is_empty() {
                eprintln!("ERROR: --target-hash value must not be empty");
                return 2;
            }
            target_hash = Some(v.to_string());
        } else if let Some(v) = arg.strip_prefix("--target-hash=") {
            let v = v.trim();
            if v.is_empty() {
                eprintln!("ERROR: --target-hash value must not be empty");
                return 2;
            }
            target_hash = Some(v.to_string());
        } else if arg == "--timeout" {
            if i + 1 >= args.len() {
                eprintln!("ERROR: --timeout requires a value");
                return 2;
            }
            i += 1;
            match args[i].parse::<u64>() {
                Ok(t) if t >= 1 => timeout_secs = t,
                _ => {
                    eprintln!("ERROR: Invalid --timeout value '{}'", args[i]);
                    return 2;
                }
            }
        } else if let Some(v) = arg.strip_prefix("--timeout=") {
            match v.parse::<u64>() {
                Ok(t) if t >= 1 => timeout_secs = t,
                _ => {
                    eprintln!("ERROR: Invalid --timeout value '{v}'");
                    return 2;
                }
            }
        } else if arg == "--systemd" {
            use_systemd = true;
        } else {
            eprintln!("ERROR: Unknown argument for rollback-watch: {arg}");
            return 2;
        }
        i += 1;
    }

    let Some(target) = target_hash else {
        eprintln!("ERROR: rollback-watch requires --target-hash");
        return 2;
    };
    let Some(resolved_host) = host
        .or_else(|| load_or_create_config().host)
        .or_else(|| detect_tailscale_ip(false))
    else {
        eprintln!("ERROR: rollback-watch requires --host or an active Tailscale IPv4 address");
        return 3;
    };
    run_rollback_watch(resolved_host, port, target, timeout_secs, use_systemd)
}

pub(super) fn run_install_child(
    bin: &Path,
    host: Option<&str>,
    port: u16,
    force_restart: bool,
) -> bool {
    let mut cmd = Command::new(bin);
    cmd.arg("install");
    if let Some(h) = host.filter(|s| !s.trim().is_empty()) {
        cmd.args(["--host", h]);
    }
    cmd.args(["--port", &port.to_string()]);
    if force_restart {
        cmd.arg("--force-restart");
    }
    cmd.env_remove("AGENTSTERM_DAEMON_COMMIT");
    match cmd.status() {
        Ok(status) => status.success(),
        Err(err) => {
            eprintln!("ERROR: Failed to execute {} install: {err}", bin.display());
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn strs(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| (*s).to_string()).collect()
    }

    #[test]
    fn missing_flag_values_report_requires_a_value_and_exit_2() {
        for flag in ["--expected-hash", "--host", "--port"] {
            let args = strs(&[flag]);
            let err = parse_update_cli_args(&args)
                .err()
                .expect("expected parse error");
            assert_eq!(err, format!("{flag} requires a value"));
            assert_eq!(run_update_cli(&args, 7501), 2);
        }
        for flag in ["--host", "--port"] {
            let args = strs(&[flag]);
            let err = parse_rollback_cli_args(&args)
                .err()
                .expect("expected parse error");
            assert_eq!(err, format!("{flag} requires a value"));
            assert_eq!(run_rollback_cli(&args, 7501), 2);
        }
    }
}
