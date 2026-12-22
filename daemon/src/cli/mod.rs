//! Entry point of the `agentsterm-daemon` binary: dispatches subcommands, and runs the phone CLI
//! when invoked as `agents_term_app_cli`. Subcommands with their own argument parsing live next
//! to their subsystem (`update/cli.rs`, `reminders/cli.rs`, `desktop/cli.rs`).

pub(crate) mod app;

use std::env;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use crate::sys::config::{
    acquire_daemon_lock, daemon_commit, detect_tailscale_ip, is_valid_host, is_wildcard_host,
    load_config_if_exists, load_or_create_config, pairing_uri, rotate_token, save_config,
    BUILD_HASH, EMBEDDED_BUILD_HASH_MARKER, SERVER_VERSION,
};
use crate::sys::log::{set_level as set_log_level, LogLevel};

const USAGE: &str = "usage: agentsterm-daemon [serve|install|ensure-running|update|rollback|pairing|rotate-token|version|app|artifact|reminder|trace|desktop] [options]\n\
\n\
  serve           run the daemon (default); binds the Tailscale IPv4 unless --host is given\n\
  install         install/update systemd --user or detached+@reboot service and verify health\n\
  ensure-running  start the daemon if not already running (used by @reboot crontab)\n\
  update          download, verify, and install a daemon release (<version>|latest)\n\
  rollback        restore the previous known-good daemon binary (.prev) and restart\n\
  pairing         print the agentsterm://connect pairing URI for the Android app\n\
  rotate-token    generate a new bearer token (restart the daemon to apply)\n\
  version         print the daemon version and build hash (--hash-only for hash only)\n\
  app             inspect or drive the connected Android app (also via agents_term_app_cli symlink)\n\
  artifact        create, list, or inspect HTML artifacts for the current tab\n\
  reminder        list, search, create, update, or schedule persistent notes & reminders\n\
  trace           start or stop a Perfetto trace of the running daemon (see 'trace --help')\n\
  desktop         start, stop, or inspect the virtual desktop shown in the app (see 'desktop --help')\n\
\n\
Options:\n\
  --host HOST       bind/advertise address\n\
  --port PORT       TCP port (default: $AGENT_TERMINAL_PORT or 7501)\n\
  --force-restart   restart even if running build hash matches (install only)\n\
  --trace-dir DIR   record a Perfetto trace into DIR from startup (serve only)\n\
  --log-level LVL   log verbosity: error|warn|info|debug (default: $AGENTSTERM_LOG_LEVEL or info; serve only)\n";

fn parse_port_value(source: &str, raw: &str) -> Result<u16, String> {
    match raw.trim().parse::<u16>() {
        Ok(p) if p >= 1 => Ok(p),
        _ => Err(format!(
            "Invalid {source} value '{raw}' (expected 1..=65535)"
        )),
    }
}

fn default_port() -> Result<u16, String> {
    if let Ok(raw) = env::var("AGENT_TERMINAL_PORT") {
        if !raw.trim().is_empty() {
            return parse_port_value("AGENT_TERMINAL_PORT", &raw);
        }
    }
    Ok(7501)
}

fn resolve_default_port_or_exit() -> Result<u16, ExitCode> {
    match default_port() {
        Ok(p) => Ok(p),
        Err(err) => {
            eprintln!("ERROR: {err}");
            Err(ExitCode::from(2))
        }
    }
}

#[allow(clippy::too_many_lines)] // Top-level CLI subcommand dispatcher.
pub fn run_main() -> ExitCode {
    let args: Vec<String> = env::args().collect();

    // Support direct invocation via symlink `~/.agents-term/bin/agents_term_app_cli -> agentsterm-daemon`.
    let invoked_name = args
        .first()
        .and_then(|a| Path::new(a).file_name())
        .and_then(|n| n.to_str())
        .unwrap_or("");
    if invoked_name == "agents_term_app_cli" {
        unsafe {
            libc::signal(libc::SIGPIPE, libc::SIG_DFL);
        }
        return ExitCode::from(app::run_app_cli("agents_term_app_cli", &args[1..]) as u8);
    }

    let argv = &args[1..];
    if let Some(first) = argv.first() {
        if first == "app" {
            unsafe {
                libc::signal(libc::SIGPIPE, libc::SIG_DFL);
            }
            return ExitCode::from(app::run_app_cli("agentsterm-daemon app", &argv[1..]) as u8);
        }
        if first == "artifact" {
            unsafe {
                libc::signal(libc::SIGPIPE, libc::SIG_DFL);
            }
            let artifact_args = &argv[1..];
            if artifact_args.first().map(String::as_str) == Some("preview") {
                // Previews are rendered by the phone app, so they go through the app command channel.
                let mut forwarded = vec!["artifact-preview".to_string()];
                forwarded.extend_from_slice(&artifact_args[1..]);
                return ExitCode::from(app::run_app_cli_with_alias(
                    "agentsterm-daemon artifact",
                    &forwarded,
                    Some(("artifact-preview", "preview")),
                ) as u8);
            }
            return ExitCode::from(crate::content::artifacts::run_artifact_cli(
                "agentsterm-daemon artifact",
                artifact_args,
            ) as u8);
        }
        if first == "reminder" {
            unsafe {
                libc::signal(libc::SIGPIPE, libc::SIG_DFL);
            }
            return ExitCode::from(crate::reminders::cli::run_reminder_cli(
                "agentsterm-daemon reminder",
                &argv[1..],
            ) as u8);
        }
        if first == "update" {
            let dp = match resolve_default_port_or_exit() {
                Ok(p) => p,
                Err(code) => return code,
            };
            return ExitCode::from(crate::update::run_update_cli(&argv[1..], dp) as u8);
        }
        if first == "trace" {
            let dp = match resolve_default_port_or_exit() {
                Ok(p) => p,
                Err(code) => return code,
            };
            return ExitCode::from(crate::sys::trace::run_trace_cli(&argv[1..], dp) as u8);
        }
        if first == "desktop" {
            let dp = match resolve_default_port_or_exit() {
                Ok(p) => p,
                Err(code) => return code,
            };
            return ExitCode::from(crate::desktop::cli::run_desktop_cli(&argv[1..], dp) as u8);
        }
        if first == "rollback" {
            let dp = match resolve_default_port_or_exit() {
                Ok(p) => p,
                Err(code) => return code,
            };
            return ExitCode::from(crate::update::run_rollback_cli(&argv[1..], dp) as u8);
        }
        if first == "rollback-watch" {
            let dp = match resolve_default_port_or_exit() {
                Ok(p) => p,
                Err(code) => return code,
            };
            return ExitCode::from(crate::update::run_rollback_watch_cli(&argv[1..], dp) as u8);
        }
    }

    let mut command = "serve".to_string();
    let mut host: Option<String> = None;
    let mut port_arg: Option<u16> = None;
    let mut force_restart = false;
    let mut hash_only = false;
    let mut trace_dir: Option<PathBuf> = None;
    let mut log_level_arg: Option<LogLevel> = None;

    let mut i = 0;
    if let Some(first) = argv.first() {
        if !first.starts_with('-') {
            command = first.clone();
            i = 1;
        }
    }

    while i < argv.len() {
        let arg = &argv[i];
        if arg == "--port" {
            if i + 1 >= argv.len() {
                eprintln!("ERROR: --port requires a value");
                return ExitCode::from(2);
            }
            i += 1;
            match parse_port_value("--port", &argv[i]) {
                Ok(p) => port_arg = Some(p),
                Err(err) => {
                    eprintln!("ERROR: {err}");
                    return ExitCode::from(2);
                }
            }
        } else if let Some(v) = arg.strip_prefix("--port=") {
            match parse_port_value("--port", v) {
                Ok(p) => port_arg = Some(p),
                Err(err) => {
                    eprintln!("ERROR: {err}");
                    return ExitCode::from(2);
                }
            }
        } else if arg == "--host" {
            if i + 1 >= argv.len() {
                eprintln!("ERROR: --host requires a value");
                return ExitCode::from(2);
            }
            i += 1;
            let v = argv[i].trim();
            if v.is_empty() {
                eprintln!("ERROR: --host value must not be empty");
                return ExitCode::from(2);
            }
            if !is_valid_host(v) {
                eprintln!("ERROR: Invalid --host value '{v}' (expected an IP address or RFC-1123 hostname)");
                return ExitCode::from(2);
            }
            host = Some(v.to_string());
        } else if let Some(v) = arg.strip_prefix("--host=") {
            let v = v.trim();
            if v.is_empty() {
                eprintln!("ERROR: --host value must not be empty");
                return ExitCode::from(2);
            }
            if !is_valid_host(v) {
                eprintln!("ERROR: Invalid --host value '{v}' (expected an IP address or RFC-1123 hostname)");
                return ExitCode::from(2);
            }
            host = Some(v.to_string());
        } else if arg == "--trace-dir" || arg.starts_with("--trace-dir=") {
            let value = match arg.strip_prefix("--trace-dir=") {
                Some(v) => Some(v),
                None => {
                    i += 1;
                    argv.get(i).map(String::as_str)
                }
            };
            // An in-place restart keeps the arguments but not the working directory.
            match value.filter(|v| !v.is_empty()).map(std::path::absolute) {
                Some(Ok(dir)) => trace_dir = Some(dir),
                _ => {
                    eprintln!("ERROR: --trace-dir requires a folder");
                    return ExitCode::from(2);
                }
            }
        } else if arg == "--log-level" || arg.starts_with("--log-level=") {
            let value = match arg.strip_prefix("--log-level=") {
                Some(v) => Some(v),
                None => {
                    i += 1;
                    argv.get(i).map(String::as_str)
                }
            };
            match value.and_then(LogLevel::parse) {
                Some(lvl) => log_level_arg = Some(lvl),
                None => {
                    eprintln!("ERROR: --log-level must be one of error, warn, info, debug");
                    return ExitCode::from(2);
                }
            }
        } else if arg == "--force-restart" {
            force_restart = true;
        } else if arg == "--hash-only" {
            hash_only = true;
        } else if arg == "-h" || arg == "--help" {
            command = "help".to_string();
        } else {
            eprintln!("ERROR: Unknown argument: {arg}\n\n{USAGE}");
            return ExitCode::from(2);
        }
        i += 1;
    }

    if command != "help" {
        if force_restart && command != "install" {
            eprintln!("ERROR: --force-restart is only supported by 'install'");
            return ExitCode::from(2);
        }
        if hash_only && command != "version" {
            eprintln!("ERROR: --hash-only is only supported by 'version'");
            return ExitCode::from(2);
        }
        if trace_dir.is_some() && command != "serve" {
            eprintln!("ERROR: --trace-dir is only supported by 'serve'");
            return ExitCode::from(2);
        }
        if log_level_arg.is_some() && command != "serve" {
            eprintln!("ERROR: --log-level is only supported by 'serve'");
            return ExitCode::from(2);
        }
        if command == "version" && (host.is_some() || port_arg.is_some()) {
            eprintln!("ERROR: 'version' does not accept --host or --port");
            return ExitCode::from(2);
        }
    }

    match command.as_str() {
        "help" => {
            print!("{USAGE}");
            ExitCode::SUCCESS
        }
        "version" => {
            std::hint::black_box(EMBEDDED_BUILD_HASH_MARKER);
            if hash_only {
                println!("{BUILD_HASH}");
            } else {
                println!("{SERVER_VERSION} {}", daemon_commit());
            }
            ExitCode::SUCCESS
        }
        "install" => {
            let port = match port_arg {
                Some(p) => p,
                None => match resolve_default_port_or_exit() {
                    Ok(p) => p,
                    Err(code) => return code,
                },
            };
            ExitCode::from(crate::sys::install::run_install(host, port, force_restart) as u8)
        }
        "ensure-running" => {
            let port = match port_arg {
                Some(p) => p,
                None => match resolve_default_port_or_exit() {
                    Ok(p) => p,
                    Err(code) => return code,
                },
            };
            ExitCode::from(crate::sys::install::run_ensure_running(host, port) as u8)
        }
        "pairing" | "rotate-token" => {
            let existing = load_config_if_exists();
            let Some(resolved_host) = host
                .or_else(|| existing.as_ref().and_then(|c| c.host.clone()))
                .or_else(|| detect_tailscale_ip(false))
            else {
                eprintln!(
                    "ERROR: Tailscale has no IPv4 address (or tailscale CLI not found); run 'sudo tailscale up' and retry, or pass --host."
                );
                return ExitCode::from(3);
            };
            if !is_valid_host(&resolved_host) {
                eprintln!("ERROR: Invalid host value '{resolved_host}'");
                return ExitCode::from(2);
            }
            let resolved_port = match port_arg.or_else(|| existing.as_ref().and_then(|c| c.port)) {
                Some(p) => p,
                None => match resolve_default_port_or_exit() {
                    Ok(p) => p,
                    Err(code) => return code,
                },
            };
            let cfg = if command == "rotate-token" {
                rotate_token()
            } else {
                load_or_create_config()
            };
            let uri = pairing_uri(&resolved_host, resolved_port, &cfg.token);
            if command == "pairing" {
                println!("Host:  {resolved_host}");
                println!("Port:  {resolved_port}");
                println!("Token: {}", cfg.token);
                println!();
            } else {
                println!("Rotated bearer token. Restart the daemon to apply.");
            }
            println!("{uri}");
            ExitCode::SUCCESS
        }
        "serve" => {
            let port = match port_arg {
                Some(p) => p,
                None => match resolve_default_port_or_exit() {
                    Ok(p) => p,
                    Err(code) => return code,
                },
            };
            let Some(bind_host) = host
                .or_else(|| {
                    env::var("AGENTSTERM_HOST")
                        .ok()
                        .map(|s| s.trim().to_string())
                        .filter(|s| !s.is_empty())
                })
                .or_else(|| detect_tailscale_ip(false))
            else {
                eprintln!(
                    "ERROR: Tailscale has no IPv4 address (or tailscale CLI not found); run 'sudo tailscale up' and retry, or pass --host."
                );
                return ExitCode::from(3);
            };

            if !is_valid_host(&bind_host) {
                eprintln!(
                    "ERROR: Invalid host value '{bind_host}' (expected an IP address or RFC-1123 hostname)"
                );
                return ExitCode::from(2);
            }

            let daemon_lock = match acquire_daemon_lock() {
                Ok(lock) => lock,
                Err(err) => {
                    eprintln!("Failed to acquire daemon lock: {err}");
                    return ExitCode::from(1);
                }
            };
            let mut cfg = load_or_create_config();
            let next_host = if is_wildcard_host(&bind_host) {
                cfg.host.clone()
            } else {
                Some(bind_host.clone())
            };
            if cfg.host != next_host || cfg.port != Some(port) {
                cfg.host = next_host;
                cfg.port = Some(port);
                let _ = save_config(&cfg);
            }

            let resolved_log_level = log_level_arg
                .or_else(LogLevel::from_env)
                .unwrap_or(LogLevel::Info);
            set_log_level(resolved_log_level);

            let mut serve_args = vec![
                "serve".to_string(),
                "--host".to_string(),
                bind_host.clone(),
                "--port".to_string(),
                port.to_string(),
            ];
            if let Some(dir) = &trace_dir {
                serve_args.push("--trace-dir".to_string());
                serve_args.push(dir.to_string_lossy().into_owned());
            }
            if resolved_log_level != LogLevel::Info {
                serve_args.push("--log-level".to_string());
                serve_args.push(resolved_log_level.as_str().to_string());
            }

            match crate::update::check_startup_crash_loop_guard(&serve_args) {
                Ok(Some(plan)) => {
                    drop(daemon_lock);
                    if let Err(err) = plan.exec() {
                        eprintln!("Failed to execv rollback daemon: {err}");
                        return ExitCode::from(1);
                    }
                    return ExitCode::SUCCESS;
                }
                Ok(None) => {}
                Err(err) => {
                    eprintln!("Startup crash-loop rollback failed: {err}");
                }
            }

            let rt = match tokio::runtime::Builder::new_multi_thread()
                .enable_all()
                .build()
            {
                Ok(rt) => rt,
                Err(err) => {
                    eprintln!("Failed to build tokio runtime: {err}");
                    return ExitCode::from(1);
                }
            };
            let run_result = rt.block_on(crate::server::run_daemon(
                bind_host.clone(),
                port,
                cfg.token,
                trace_dir,
            ));
            drop(rt);
            drop(daemon_lock);

            match run_result {
                Ok(Some(plan)) => {
                    if let Err(err) = plan.exec() {
                        eprintln!("Failed to execv updated daemon: {err}");
                        ExitCode::from(1)
                    } else {
                        ExitCode::SUCCESS
                    }
                }
                Ok(None) => ExitCode::SUCCESS,
                Err(err) => {
                    eprintln!("Failed to start daemon on {bind_host}:{port}: {err}");
                    ExitCode::from(1)
                }
            }
        }
        other => {
            eprint!("Unknown command: {other}\n\n{USAGE}");
            ExitCode::from(2)
        }
    }
}
